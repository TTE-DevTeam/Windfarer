/*
 * This file is part of Movecraft.
 *
 *     Movecraft is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Movecraft is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with Movecraft.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.countercraft.movecraft.async;

import com.google.common.collect.Lists;
import net.countercraft.movecraft.CruiseDirection;
import net.countercraft.movecraft.Movecraft;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.async.rotation.RotationTask;
import net.countercraft.movecraft.async.translation.TranslationTask;
import net.countercraft.movecraft.craft.*;
import net.countercraft.movecraft.craft.controller.AbstractRotationController;
import net.countercraft.movecraft.craft.state.CraftState;
import net.countercraft.movecraft.craft.state.CraftStateHandle;
import net.countercraft.movecraft.craft.controller.directControl.DirectControlController;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.events.CraftReleaseEvent;
import net.countercraft.movecraft.events.InitiateTranslateEvent;
import net.countercraft.movecraft.events.RunnableRegistrationEvent;
import net.countercraft.movecraft.mapUpdater.MapUpdateManager;
import net.countercraft.movecraft.mapUpdater.update.BlockCreateCommand;
import net.countercraft.movecraft.mapUpdater.update.ExplosionUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.PostMovementCommand;
import net.countercraft.movecraft.mapUpdater.update.UpdateCommand;
import net.countercraft.movecraft.util.MathUtils;
import net.countercraft.movecraft.util.hitboxes.*;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Deprecated
public class AsyncManager extends BukkitRunnable {

    private static final double ARCSIN_ONE_HALF = 0.523598776;

    private Map<Integer, List<Runnable>> tickFunctions;
    private int maxInterval;
    private int currentTick = 1;

    private final Map<AbstractAsyncTask, Ownership> ownershipMap = new HashMap<>();
    private final BlockingQueue<AbstractAsyncTask> finishedAlgorithms = new LinkedBlockingQueue<>();
    private final Set<MovementStates> clearanceSet = new HashSet<>();
    private final Map<Craft, Integer> cooldownCache = new WeakHashMap<>();

    public AsyncManager() {

    }

    private Map<Integer, List<Runnable>> getTickFunctions() {
        if (this.tickFunctions != null) {
            return this.tickFunctions;
        }
        this.tickFunctions = new HashMap<>();

        RunnableRegistrationEvent registrationEvent = new RunnableRegistrationEvent(this.tickFunctions);
        Bukkit.getPluginManager().callEvent(registrationEvent);
        int maxIntervalTmp = 0;
        for (Integer i : this.tickFunctions.keySet()) {
            if (i > maxIntervalTmp) {
                maxIntervalTmp = i;
            }
        }
        this.maxInterval = maxIntervalTmp;

        return this.tickFunctions;
    }

    /**
     * Queue an operation for its craft. The operation waits for the craft to be free (in the order of the requests,
     * without blocking a thread) and is dropped if the craft stays busy for too long.
     */
    public void submitTask(AbstractAsyncTask task, Craft c) {
        Objects.requireNonNull(task, "task");
        submitTask(() -> task, c);
    }

    /**
     * Preferred submission form. The task is constructed only after the craft states have
     * been reserved, so snapshots such as the hitbox are taken from the craft's current
     * state rather than from the time the request was queued.
     */
    public void submitTask(Supplier<? extends AbstractAsyncTask> taskFactory, Craft c) {
        Objects.requireNonNull(taskFactory, "taskFactory");
        Objects.requireNonNull(c, "craft");

        // AsyncManager's ownership maps and queues are tick-thread state. Marshal plugin
        // calls made from other threads instead of racing its scheduler loop.
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(Movecraft.getInstance(), () -> submitTask(taskFactory, c));
            return;
        }

        if (!CraftManager.getInstance().isStillAlive(c)) {
            MovementCompletion.movementFinished(c);
            return;
        }

        // Granted immediately if the craft is free. The future may complete on any thread, the rest is tick thread state.
        MovementStates.reserve(c).whenComplete((states, throwable) -> {
            if (Bukkit.isPrimaryThread()) {
                startTask(taskFactory, c, states, throwable);
            } else {
                Bukkit.getScheduler().runTask(Movecraft.getInstance(), () -> startTask(taskFactory, c, states, throwable));
            }
        });
    }

    private void startTask(Supplier<? extends AbstractAsyncTask> taskFactory, Craft craft, MovementStates states, Throwable throwable) {
        if (throwable != null) {
            Throwable cause = throwable;
            while (cause instanceof CompletionException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause instanceof TimeoutException) {
                if (CraftManager.getInstance().isStillAlive(craft)) {
                    Movecraft.getInstance().getLogger().warning(
                            "Movement of craft " + craft.getUUID() + " was dropped as the craft was/is busy! State: " + craft.getStateTracker()
                    );
                }
            } else {
                Movecraft.getInstance().getLogger().log(java.util.logging.Level.SEVERE, "Could not reserve craft " + craft.getUUID() + " for a movement", cause);
            }
            // The movement does not take place
            MovementCompletion.movementFinished(craft);
            return;
        }

        if (!CraftManager.getInstance().isStillAlive(craft)) {
            states.release();
            return;
        }

        AbstractAsyncTask task = null;
        try {
            task = Objects.requireNonNull(taskFactory.get(), "taskFactory returned null");
            ownershipMap.put(task, new Ownership(craft, states));
            task.runTask(Movecraft.getInstance());
        } catch (RuntimeException exception) {
            if (task != null) {
                ownershipMap.remove(task);
            }
            states.release();
            String taskName = task == null ? "task factory" : task.getClass().getSimpleName();
            Movecraft.getInstance().getLogger().severe(
                    "Could not schedule " + taskName
                            + " for craft " + craft.getUUID() + ": " + exception.getMessage()
            );
            exception.printStackTrace();
        }
    }

    /** The craft of a running task and the states which are held for it until its movement has ended. */
    private record Ownership(Craft craft, MovementStates states) {}

    private enum ApplyResult {
        /** Nothing was sent to the map updater, the states can be released. */
        NOTHING_SCHEDULED,
        /** Updates were sent to the map updater, whose post movement step releases the states after them. */
        SCHEDULED,
        /** The craft can't be switched to execution right now, the completed task must be processed again later. */
        DEFERRED
    }

    public void submitCompletedTask(AbstractAsyncTask task) {
        finishedAlgorithms.add(task);
    }

    private void processAlgorithmQueue() {
        int runLength = 10;
        int queueLength = finishedAlgorithms.size();

        runLength = Math.min(runLength, queueLength);

        for (int i = 0; i < runLength; i++) {
            ApplyResult result = ApplyResult.NOTHING_SCHEDULED;
            AbstractAsyncTask poll = finishedAlgorithms.poll();
            if (poll == null) {
                continue;
            }
            Ownership owned = ownershipMap.remove(poll);
            if (owned == null) {
                // A stale/duplicate completion must not block other queued algorithms.
                continue;
            }
            final Craft c = owned.craft();
            final MovementStates states = owned.states();

            try {
                Throwable executionFailure = poll.getExecutionFailure();
                if (executionFailure != null) {
                    Movecraft.getInstance().getLogger().severe(
                            "Async operation " + poll.getClass().getSimpleName()
                                    + " failed for craft " + c.getUUID()
                                    + "; releasing its processing lock."
                    );
                } else if (poll instanceof TranslationTask task) {
                    result = processTranslation(task, c, states);
                } else if (poll instanceof RotationTask task) {
                    result = processRotation(task, c, states);
                }
            } catch (Throwable exception) {
                Movecraft.getInstance().getLogger().severe(
                        "Could not apply completed " + poll.getClass().getSimpleName()
                                + " for craft " + c.getUUID() + "; releasing its processing lock."
                );
                exception.printStackTrace();
                result = ApplyResult.NOTHING_SCHEDULED;
            }

            if (result == ApplyResult.DEFERRED) {
                // The craft is still calculating (keeps its states), the result is applied as soon as the
                // craft can be switched to execution, e.g. after a status update has finished reading it.
                ownershipMap.put(poll, owned);
                finishedAlgorithms.add(poll);
                continue;
            }

            // only release the craft's states if you didn't send any updates to the
            // map updater. Otherwise the map updater releases them once it is done.
            if (result == ApplyResult.NOTHING_SCHEDULED) {
                clear(states);
            }
        }
    }

    /**
     * Processes translation task for its corresponding craft
     * @param task the task to process
     * @param c the craft this task belongs to
     * @param states the states held for this movement
     * @return what happened to the states, see {@link ApplyResult}
     */
    private ApplyResult processTranslation(@NotNull final TranslationTask task, @NotNull final Craft c, @NotNull final MovementStates states) {

        // The states were reset while the task was running: the craft was moved on by someone else, forget the result
        if (!states.isActive()) {
            return ApplyResult.NOTHING_SCHEDULED;
        }

        // Check that the craft hasn't been sneakily unpiloted

        if (task.failed() && !task.isCollisionExplosion()) {
            // The craft translation failed
            if (!(c instanceof SinkingCraft))
                c.getAudience().sendMessage(Component.text(task.getFailMessage()));
            return ApplyResult.NOTHING_SCHEDULED;
        }

        // From here on the shape of the craft changes: calculation -> execution
        if (!states.tryEnterExecution()) {
            return ApplyResult.DEFERRED;
        }

        if (task.failed()) {
            // The craft translation failed with a collision explosion
            if (!(c instanceof SinkingCraft))
                c.getAudience().sendMessage(Component.text(task.getFailMessage()));

            c.setHitBox(task.getNewHitBox());
            c.setFluidLocations(task.getNewFluidList());
            CraftManager.getInstance().addReleaseTask(c);
            return scheduleUpdates(c, task.getUpdates(), states);
        }
        // The craft is clear to move, perform the block updates
        c.setHitBox(task.getNewHitBox());
        c.setFluidLocations(task.getNewFluidList());
        return scheduleUpdates(c, task.getUpdates(), states);
    }

    /**
     * Sends the updates of a movement to the map updater, followed by the post movement steps, which release the movement's states.
     */
    private ApplyResult scheduleUpdates(@NotNull Craft craft, @NotNull Collection<UpdateCommand> updates, @NotNull MovementStates states) {
        if (updates.isEmpty()) {
            return ApplyResult.NOTHING_SCHEDULED;
        }
        MapUpdateManager.getInstance().scheduleUpdates(updates);
        // The queue of the map updater is FIFO, so this is executed after the updates
        MapUpdateManager.getInstance().scheduleUpdate(new PostMovementCommand(craft, states));
        return ApplyResult.SCHEDULED;
    }

    /**
     * Processes rotation task for its corresponding craft
     * @param task the task to process
     * @param c the craft this task belongs to
     * @return true if translation task succeded to process, otherwise false
     */
    private ApplyResult processRotation(@NotNull final RotationTask task, @NotNull final Craft c, @NotNull final MovementStates states) {
        // The states were reset while the task was running: the craft was moved on by someone else, forget the result
        if (!states.isActive()) {
            return ApplyResult.NOTHING_SCHEDULED;
        }

        // Check that the craft hasn't been sneakily unpiloted
        if (!(c instanceof PilotedCraft) && !task.getIsSubCraft())
            return ApplyResult.NOTHING_SCHEDULED;

        if (task.isFailed()) {
            // The craft translation failed, don't try to notify
            // them if there is no pilot
            c.getAudience().sendMessage(Component.text(task.getFailMessage()));
            return ApplyResult.NOTHING_SCHEDULED;
        }

        // From here on the shape of the craft changes: calculation -> execution
        if (!states.tryEnterExecution()) {
            return ApplyResult.DEFERRED;
        }

        c.setHitBox(task.getNewHitBox());
        c.setFluidLocations(task.getNewFluidList());
        return scheduleUpdates(c, task.getUpdates(), states);
    }

    public static void processCruise() {
        for (Craft craft : CraftManager.getInstance()) {
            if (craft == null || craft.getStateTracker().isMovingOrChangingShape() || !craft.getCruising())
                continue;

            long ticksElapsed = (System.currentTimeMillis() - craft.getLastCruiseUpdate()) / 50;
            World w = craft.getWorld();
            // if the craft should go slower underwater, make
            // time pass more slowly there
            if (craft.getCraftProperties().get(PropertyKeys.HALF_SPEED_UNDERWATER)
                    && craft.getHitBox().getMinY() < w.getSeaLevel())
                ticksElapsed >>= 1;

            int cruiseSkipBlocks = craft.getCraftProperties().get(PropertyKeys.CRUISE_SKIP_BLOCKS, w);

            int tickCoolDown;
            if (Movecraft.getInstance().getAsyncManager().cooldownCache.containsKey(craft)) {
                tickCoolDown = Movecraft.getInstance().getAsyncManager().cooldownCache.get(craft);
            }
            else {
                tickCoolDown = craft.getTickCooldown();
                Movecraft.getInstance().getAsyncManager().cooldownCache.put(craft,tickCoolDown);
            }

            int vertCruiseSkipBlocks = craft.getCraftProperties().get(PropertyKeys.VERT_CRUISE_SKIP_BLOCKS).get(craft.getWorld());
            CruiseDirection direction = craft.getCruiseDirection().clone();
            int jumpDistance = 1 + (direction.isVertical() ? vertCruiseSkipBlocks : cruiseSkipBlocks);

            // Direct control: Call controller and take over values if necessary
            if (craft instanceof PlayerCraft playerCraft) {
                // TODO: Find a prettier way than ... this
                if (!direction.isVertical() && playerCraft.getCraftProperties().get(PropertyKeys.CAN_DIRECT_CONTROL)) {
                    DirectControlController dcController = playerCraft.getCraftProperties().get(PropertyKeys.DIRECT_CONTROL_CONTROLLER);
                    if (dcController != null) {
                        AtomicInteger newTickCooldown = new AtomicInteger(tickCoolDown);
                        CruiseDirection dcCruiseDirection = direction.clone();
                        if (dcController.onPreCruise(dcCruiseDirection, playerCraft, newTickCooldown::set, tickCoolDown)) {
                            tickCoolDown = newTickCooldown.get();
                            direction = dcCruiseDirection;
                        }
                    }
                }
            }

            if (craft.getCruiseCooldownMultiplier() != 0) {
                tickCoolDown *= craft.getCruiseCooldownMultiplier();
            }

            if (Math.abs(ticksElapsed) < tickCoolDown)
                continue;

            Movecraft.getInstance().getAsyncManager().cooldownCache.remove(craft);

            Vector cruiseVector = direction.multiply(jumpDistance);

            if (craft.getCraftProperties().get(PropertyKeys.GEAR_SHIFT_AFFECT_CRUISE_SKIP_BLOCKS)) {
                final int gearshift = craft.getCurrentGear();
                cruiseVector.multiply(gearshift);
            }
            if (craft.getCraftProperties().get(PropertyKeys.CRUISE_ON_PILOT)) {
                cruiseVector.setY(craft.getCraftProperties().get(PropertyKeys.CRUISE_ON_PILOT_VERT_MOVE));
            }

            // TODO: GEAR_SHIFT respection?
            InitiateTranslateEvent initiateTranslateEvent = new InitiateTranslateEvent(craft, cruiseVector.clone().multiply(cruiseVector.length()));
            Bukkit.getServer().getPluginManager().callEvent(initiateTranslateEvent);
            if (initiateTranslateEvent.isCancelled()) {
                // The cruise tick was used up, even if it did not result in a translation: a listener (or the rotation
                // controller, which turns the craft instead) took over the movement of this tick
                craft.setLastCruiseUpdate(System.currentTimeMillis());
                continue;
            }
            final AbstractRotationController rotationController = craft.getCraftProperties().get(PropertyKeys.ROTATION_CONTROLLER);
            if (rotationController != null) {
                rotationController.onInitiateTranslation(initiateTranslateEvent);
                if (initiateTranslateEvent.isCancelled()) {
                    // Same here, e.g. the steering wheel controller schedules a rotation and cancels the translation
                    craft.setLastCruiseUpdate(System.currentTimeMillis());
                    continue;
                }
            }
            cruiseVector = initiateTranslateEvent.getTranslationDirection();
            Vector discreteTranslation = craft.translate(craft.getWorld(), cruiseVector);
            craft.setLastTranslation(new MovecraftLocation((int) discreteTranslation.getX(), (int) discreteTranslation.getY(), (int) discreteTranslation.getZ()));
            craft.setLastCruiseUpdate(System.currentTimeMillis());
        }
    }

    //Controls sinking crafts
    public static void processSinking() {
        //copy the crafts before iteration to prevent concurrent modifications
        List<Craft> crafts = Lists.newArrayList(CraftManager.getInstance());
        for (Craft craft : crafts) {
            if (!(craft instanceof SinkingCraft))
                continue;

            if (craft.getHitBox().isEmpty() /*|| craft.getHitBox().getMinY() < (craft.getWorld().getMinHeight() +5 )*/) {
                CraftManager.getInstance().release(craft, CraftReleaseEvent.Reason.SUNK, false);
                continue;
            }

            long ticksElapsed = (System.currentTimeMillis() - craft.getLastCruiseUpdate()) / 50;
            if (Math.abs(ticksElapsed) < craft.getCraftProperties().get(PropertyKeys.SINK_RATE_TICKS))
                continue;

            // Do this first so we stay in sync with the rate
            craft.setLastCruiseUpdate(System.currentTimeMillis());

            int dx = 0;
            int dz = 0;
            if (craft.getCraftProperties().get(PropertyKeys.KEEP_MOVING_ON_SINK)) {
                dx = craft.getLastTranslation().getX();
                dz = craft.getLastTranslation().getZ();
            }
            // The translation task of the sinking craft (see SinkingCraftImpl) handles the actual sinking process
            craft.translate(dx, -1, dz);
        }
    }


    public void run() {
        clearAll();

        Map<Integer, List<Runnable>> functions = this.getTickFunctions();

        for (Map.Entry<Integer, List<Runnable>> entry : functions.entrySet()) {
            if (this.currentTick % entry.getKey() == 0) {
                for (Runnable function : entry.getValue()) {
                    try {
                        function.run();
                    } catch(Exception exception) {
                        // TODO: Log error!
                    }
                }
            }
        }
        // TODO: This is probably not correct!
        this.currentTick++;
        if (this.currentTick > this.maxInterval) {
            this.currentTick = 1;
        }

        processAlgorithmQueue();

        // now cleanup craft that are bugged and have not moved in the past 60 seconds,
        //  but have no pilot or are still moving
        // The second value is how long a single movement may be in progress, big crafts need a while to be moved
        for (Craft craft : CraftManager.getInstance()) {
            if (craft.shouldAutoRelease(60000, 30000)) {
                CraftManager.getInstance().release(craft, CraftReleaseEvent.Reason.INACTIVE, true);
            }
        }
    }

    private void clear(MovementStates states) {
        clearanceSet.add(states);
    }

    private void clearAll() {
        for (MovementStates states : clearanceSet) {
            states.release();
        }

        clearanceSet.clear();
    }
}
