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

package net.countercraft.movecraft.async.rotation;

import net.countercraft.movecraft.CruiseDirection;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.MovecraftRotation;
import net.countercraft.movecraft.TrackedLocation;
import net.countercraft.movecraft.async.FuelAwareAsyncTask;
import net.countercraft.movecraft.config.Settings;
import net.countercraft.movecraft.craft.*;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.events.CraftRotateEvent;
import net.countercraft.movecraft.events.CraftSinkEvent;
import net.countercraft.movecraft.events.CraftStopCruiseEvent;
import net.countercraft.movecraft.events.CraftTeleportEntityEvent;
import net.countercraft.movecraft.localisation.I18nSupport;
import net.countercraft.movecraft.mapUpdater.update.CraftRotateCommand;
import net.countercraft.movecraft.mapUpdater.update.EntityUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.UpdateCommand;
import net.countercraft.movecraft.util.MathUtils;
import net.countercraft.movecraft.util.NamespacedIDUtil;
import net.countercraft.movecraft.util.hitboxes.BitmapHitBox;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import net.countercraft.movecraft.util.hitboxes.SynchronizedBitmapHitBox;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;

import static net.countercraft.movecraft.util.MathUtils.withinWorldBorder;

public class RotationTask extends FuelAwareAsyncTask {
    private MovecraftLocation originPoint;
    private final MovecraftLocation requestedOriginOffset;
    private final MovecraftRotation rotation;
    private World w;
    private final boolean isSubCraft;
    private boolean failed = false;
    private String failMessage;
    //private final MovecraftLocation[] blockList;    // used to be final, not sure why. Changed by Mark / Loraxe42
    private Set<UpdateCommand> updates = new HashSet<>();
    protected BiConsumer<Craft, MovecraftRotation> rotationProcessor = (craft, rotation) -> {
        if (craft.getCruising()) {
            CruiseDirection direction = craft.getCruiseDirection();
            // TODO: Add event or something here so we can properly control the cruise direction rotation
            craft.setCruiseDirection(direction.getRotated2D(rotation));
        }
    };

    private MutableHitBox oldHitBox;
    private MutableHitBox newHitBox;
    private MutableHitBox oldFluidList;
    private MutableHitBox newFluidList;

    public RotationTask(Craft c, MovecraftLocation originPoint, MovecraftRotation rotation, World w, boolean isSubCraft) {
        this(c, originPoint, rotation, w, isSubCraft, null);
    }

    public RotationTask(Craft c, MovecraftLocation originPoint, MovecraftRotation rotation, World w, boolean isSubCraft, BiConsumer<Craft, MovecraftRotation> rotationProcessor) {
        super(c);
        this.originPoint = originPoint;
        this.requestedOriginOffset = originPoint.subtract(c.getCraftOrigin());
        this.rotation = rotation;
        this.w = w;
        this.isSubCraft = isSubCraft;
        this.newHitBox = new SynchronizedBitmapHitBox();
        this.oldHitBox = new BitmapHitBox(c.getHitBox());
        this.oldFluidList = new BitmapHitBox(c.getFluidLocations());
        this.newFluidList = new SynchronizedBitmapHitBox(c.getFluidLocations());
        if (rotationProcessor != null) {
            this.rotationProcessor = rotationProcessor;
        }
    }

    public RotationTask(Craft c, MovecraftLocation originPoint, MovecraftRotation rotation, World w) {
        this(c,originPoint,rotation,w,false);
    }

    public RotationTask(Craft c, MovecraftLocation originPoint, MovecraftRotation rotation, World w, BiConsumer<Craft, MovecraftRotation> rotationProcessor) {
        this(c,originPoint,rotation,w,false, rotationProcessor);
    }

    @Override
    protected void execute() {
        // Tasks may wait in AsyncManager's per-craft queue. Rebuild the snapshot only
        // after the lock is acquired, and keep the requested pivot relative to the
        // craft origin so a preceding translation does not leave it behind in the world.
        this.originPoint = craft.getCraftOrigin().add(requestedOriginOffset);
        this.w = craft.getWorld();
        this.oldHitBox = new BitmapHitBox(craft.getHitBox());
        this.newHitBox = new SynchronizedBitmapHitBox();
        this.oldFluidList = new BitmapHitBox(craft.getFluidLocations());
        this.newFluidList = new SynchronizedBitmapHitBox(craft.getFluidLocations());

        if(oldHitBox.isEmpty())
            return;

        if (getCraft().getDisabled() && !canRotateWhileDisabled()) {
            failed = true;
            failMessage = I18nSupport.getInternationalisedString("Translation - Failed Craft Is Disabled");
        }

        // check for fuel, burn some from a furnace if needed. Blocks of coal are supported, in addition to coal and charcoal
        if (!checkFuel()) {
            failMessage = I18nSupport.getInternationalisedString("Translation - Failed Craft out of fuel");
            failed = true;
            if (craft.getCraftProperties().get(PropertyKeys.SINK_WHEN_OUT_OF_FUEL)) {
                craft.setCruising(false, CraftStopCruiseEvent.Reason.CRAFT_SUNK);
                CraftManager.getInstance().sink(craft, CraftSinkEvent.SIMPLE_SINK_REASONS.OUT_OF_FUEL);
            }
            return;
        }
        // if a subcraft, find the parent craft. If not a subcraft, it is it's own parent
        Set<Craft> craftsInWorld = CraftManager.getInstance().getCraftsInWorld(getCraft().getWorld());
        Craft parentCraft = getCraft();
        for (Craft craft : craftsInWorld) {
            if ( craft != getCraft() && !craft.getHitBox().intersection(oldHitBox).isEmpty()) {
                parentCraft = craft;
                break;
            }
        }

        final BitmapHitBox collisionBox = new BitmapHitBox();
        for(MovecraftLocation originalLocation : oldHitBox){
            MovecraftLocation newLocation = MathUtils.rotateVec(rotation,originalLocation.subtract(originPoint)).add(originPoint);
            newHitBox.add(newLocation);

            if (!withinWorldBorder(craft.getWorld(), newLocation)) {
                failMessage = I18nSupport.getInternationalisedString("Rotation - Failed Craft cannot pass world border") + String.format(" @ %d,%d,%d", newLocation.getX(), newLocation.getY(), newLocation.getZ());
                failed = true;
                return;
            }

            final Block newBlock = newLocation.toBukkit(w).getBlock();
            Material newMaterial = newBlock.getType();
            NamespacedKey newID = NamespacedIDUtil.getBlockID(newBlock);
            if (newMaterial.isAir() || (newMaterial == Material.PISTON_HEAD) || craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(newID))
                continue;

            // TODO: Fire CraftObstructedEvent and listen to the result of that
            if (!oldHitBox.contains(newLocation)) {
                failed = true;
                failMessage = String.format(I18nSupport.getInternationalisedString("Rotation - Craft is obstructed") + " @ %d,%d,%d", newLocation.getX(), newLocation.getY(), newLocation.getZ());
                break;
            }
        }

        if (failed) {
            return;
        }

        if (!oldFluidList.isEmpty()) {
            for (MovecraftLocation fluidLoc : oldFluidList) {
                newFluidList.add(MathUtils.rotateVec(rotation, fluidLoc.subtract(originPoint)).add(originPoint));
            }
        }

        //call event
        CraftRotateEvent event = new CraftRotateEvent(craft, rotation, originPoint, oldHitBox, newHitBox);
        Bukkit.getServer().getPluginManager().callEvent(event);
        if(event.isCancelled()){
            failed = true;
            failMessage = event.getFailMessage();
            return;
        }
        if (parentCraft != craft) {
            parentCraft.getFluidLocations().removeAll(oldFluidList);
            parentCraft.getFluidLocations().addAll(newFluidList);
        }

        // Rotates the craft's tracked locations, and all parent craft's.
        MovecraftLocation oldOrigin = craft.getCraftOrigin();
        MovecraftLocation vectorRotated = MathUtils.rotateVec(rotation, oldOrigin.subtract(originPoint));
        craft.setDataTag(Craft.CRAFT_ORIGIN, originPoint.add(vectorRotated));
        Craft temp = craft;
        // recursion through all subcrafts is not necessary as the trackedlocations are transferred to the subcraft
        //do {
            for (Set<TrackedLocation> locations : temp.getTrackedLocations().values()) {
                for (TrackedLocation location : locations) {
                    location.rotate(rotation);
                }
            }
        //} while (temp instanceof SubCraft && (temp = ((SubCraft) temp).getParent()) != null);

        updates.add(new CraftRotateCommand(getCraft(),originPoint, rotation));
        //rotate entities in the craft
        Location tOP = new Location(getCraft().getWorld(), originPoint.getX(), originPoint.getY(), originPoint.getZ());
        tOP.setX(tOP.getBlockX() + 0.5);
        tOP.setZ(tOP.getBlockZ() + 0.5);

        rotateEntitiesOnCraft(tOP);

        final Craft craft1 = getCraft();
        if (this.rotationProcessor != null) {
            this.rotationProcessor.accept(craft1, rotation);
        }

        // if you rotated a subcraft, update the parent with the new blocks
        if (!this.isSubCraft) {
            return;
        }
        // also find the furthest extent from center and notify the player of the new direction
        int farthestX = 0;
        int farthestZ = 0;
        for (MovecraftLocation loc : newHitBox) {
            if (Math.abs(loc.getX() - originPoint.getX()) > Math.abs(farthestX))
                farthestX = loc.getX() - originPoint.getX();
            if (Math.abs(loc.getZ() - originPoint.getZ()) > Math.abs(farthestZ))
                farthestZ = loc.getZ() - originPoint.getZ();
        }
        Component faceMessage = I18nSupport.getInternationalisedComponent("Rotation - Farthest Extent Facing")
                .append(Component.text(" "));

        faceMessage = faceMessage.append(getRotationMessage(farthestX, farthestZ));
        craft1.getAudience().sendMessage(faceMessage);

        craftsInWorld = CraftManager.getInstance().getCraftsInWorld(craft1.getWorld());
        //TODO: Sure??? We only need to do this for the parent actually...
        for (Craft craft : craftsInWorld) {
            if (newHitBox.intersection(craft.getHitBox()).isEmpty() || craft == craft1) {
                continue;
            }
            //newHitBox.addAll(CollectionUtils.filter(craft.getHitBox(),newHitBox));
            //craft.setHitBox(newHitBox);
            if (Settings.Debug) {
                Bukkit.broadcastMessage(String.format("Size of %s hitbox: %d, Size of %s hitbox: %d", this.craft.getCraftProperties().getName(), newHitBox.size(), craft.getCraftProperties().getName(), craft.getHitBox().size()));
            }
            craft.setHitBox(craft.getHitBox().difference(oldHitBox).union(newHitBox));
            if (Settings.Debug){
                Bukkit.broadcastMessage(String.format("Hitbox of craft %s intersects hitbox of craft %s", this.craft.getCraftProperties().getName(), craft.getCraftProperties().getName()));
                Bukkit.broadcastMessage(String.format("Size of %s hitbox: %d, Size of %s hitbox: %d", this.craft.getCraftProperties().getName(), newHitBox.size(), craft.getCraftProperties().getName(), craft.getHitBox().size()));
            }
            break;
        }
    }

    private Component getRotationMessage(int farthestX, int farthestZ) {
        if (Math.abs(farthestX) > Math.abs(farthestZ)) {
            if (farthestX > 0) {
                return I18nSupport.getInternationalisedComponent("Contact/Subcraft Rotate - East");
            } else {
                return I18nSupport.getInternationalisedComponent("Contact/Subcraft Rotate - West");
            }
        } else {
            if (farthestZ > 0) {
                return I18nSupport.getInternationalisedComponent("Contact/Subcraft Rotate - South");
            } else {
                return I18nSupport.getInternationalisedComponent("Contact/Subcraft Rotate - North");
            }
        }
    }

    /**
     * @return true if the craft may rotate although it is disabled
     */
    protected boolean canRotateWhileDisabled() {
        return false;
    }

    /**
     * @return true if entities on the craft are rotated along with it
     */
    protected boolean shouldRotateEntities() {
        return craft.getCraftProperties().get(PropertyKeys.CAN_MOVE_ENTITIES);
    }

    /**
     * @return true if the given entity is not rotated along with the craft
     */
    protected boolean isEntityExcluded(@NotNull Entity entity) {
        return craft.getCraftProperties().get(PropertyKeys.ONLY_MOVE_PLAYERS)
                && !Settings.alwaysMovedEntities.contains(entity.getType().getKey());
    }

    private void rotateEntitiesOnCraft(Location tOP) {
        if (!shouldRotateEntities()) {
            return;
        }

        Location midpoint = new Location(
                craft.getWorld(),
                (oldHitBox.getMaxX() + oldHitBox.getMinX())/2.0,
                (oldHitBox.getMaxY() + oldHitBox.getMinY())/2.0,
                (oldHitBox.getMaxZ() + oldHitBox.getMinZ())/2.0);

        Set<Entity> entitiesToTeleport = new HashSet<>();
        for(Entity entity : craft.getWorld().getNearbyEntities(midpoint,
                oldHitBox.getXLength() / 2.0 + 1,
                oldHitBox.getYLength() / 2.0 + 2,
                oldHitBox.getZLength() / 2.0 + 1)) {

            if (isEntityExcluded(entity)) {
                continue;
            }// Player is onboard this craft

            // Do not move moving projectiles
            if (entity instanceof Projectile projectile) {
                if (projectile.isOnGround()) {
                    continue;
                }
                Vector velocity = entity.getVelocity();
                if (entity instanceof Fireball fireball) {
                    velocity = fireball.getAcceleration();
                }
                if (Math.abs(velocity.lengthSquared()) >= 0.25) {
                    continue;
                }
            }

            if (entity instanceof Player) {
                boolean skip = false;
                // Player => Check for other craft
                for (Craft craftTmp : MathUtils.craftsNearLocFast(CraftManager.getInstance().getCraftsInWorld(entity.getWorld()), entity.getLocation())) {
                    if (craftTmp == craft) {
                        continue;
                    }
                    if (craftTmp instanceof PilotedCraft pilotedCraft && pilotedCraft.getPilotEntity() == entity) {
                        skip = true;
                        break;
                    }
                    if (craftTmp.getHitBox().contains(entity.getLocation().getBlockX(), entity.getLocation().getBlockY(), entity.getLocation().getBlockZ())) {
                        // Because of squadrons implementing SubCraft...
                        if (craftTmp instanceof SubCraftImpl) {
                            continue;
                        }
                        skip = true;
                        break;
                    }
                }
                // DO NOT MOVE THIS PLAYER
                if (skip) {
                    continue;
                }
            }

            CraftTeleportEntityEvent e = new CraftTeleportEntityEvent(craft, entity);
            Bukkit.getServer().getPluginManager().callEvent(e);
            if (e.isCancelled())
                continue;

            // DONE: Add option to prevent pilot rotation changes on craft rotation
            entitiesToTeleport.add(entity);
        }

        // Now filter the entity list
        // Remove all passengers from the list
        Set<Entity> cleanedList = new HashSet<>(entitiesToTeleport);
        for (Entity entity : entitiesToTeleport) {
            if (entity.getPassengers() != null && !entity.getPassengers().isEmpty()) {
                cleanedList.removeAll(entity.getPassengers());
            }
        }

        if (cleanedList.isEmpty())
            return;

        for (Entity entity : cleanedList) {
            Location adjustedPLoc = entity.getLocation().subtract(tOP);

            double[] rotatedCoords = MathUtils.rotateVecNoRound(rotation,
                    adjustedPLoc.getX(), adjustedPLoc.getZ());
            float newYaw = this.craft.getCraftProperties().get(PropertyKeys.MODIFY_ENTITY_YAW_ON_ROTATION) ? rotation == MovecraftRotation.CLOCKWISE ? 90F : -90F : 0F;

            EntityUpdateCommand eUp = new EntityUpdateCommand(entity,
                    rotatedCoords[0] + tOP.getX() - entity.getLocation().getX(),
                    0,
                    rotatedCoords[1] + tOP.getZ() - entity.getLocation().getZ(),
                    newYaw,
                    0
            );
            updates.add(eUp);
        }
    }

    public MovecraftLocation getOriginPoint() {
        return originPoint;
    }

    public boolean isFailed() {
        return failed;
    }

    public String getFailMessage() {
        return failMessage;
    }

    public Set<UpdateCommand> getUpdates() {
        return updates;
    }

    public MovecraftRotation getRotation() {
        return rotation;
    }

    public boolean getIsSubCraft() {
        return isSubCraft;
    }

    public MutableHitBox getNewHitBox() {
        return newHitBox;
    }

    public MutableHitBox getNewFluidList() {
        return newFluidList;
    }
}
