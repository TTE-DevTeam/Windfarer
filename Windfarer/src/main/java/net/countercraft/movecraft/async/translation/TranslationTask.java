package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.Movecraft;
import net.countercraft.movecraft.MovecraftChunk;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.async.FuelAwareAsyncTask;
import net.countercraft.movecraft.config.Settings;
import net.countercraft.movecraft.craft.*;
import net.countercraft.movecraft.craft.type.CraftProperties;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.craft.type.property.BlockSetProperty;
import net.countercraft.movecraft.events.*;
import net.countercraft.movecraft.localisation.I18nSupport;
import net.countercraft.movecraft.mapUpdater.update.*;
import net.countercraft.movecraft.mapUpdater.update.CraftOriginUpdateCommand;
import net.countercraft.movecraft.util.MathUtils;
import net.countercraft.movecraft.util.NamespacedIDUtil;
import net.countercraft.movecraft.util.Tags;
import net.countercraft.movecraft.util.hitboxes.*;
import net.kyori.adventure.key.Key;
import org.bukkit.*;
import org.bukkit.World.Environment;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.logging.Logger;

import static net.countercraft.movecraft.util.MathUtils.withinWorldBorder;

// TODO: Different fuel usage for harvest blocks
// TODO: Ability to toggle harvesters on and off
public class TranslationTask extends FuelAwareAsyncTask {
    protected World world;
    private final boolean followCraftWorld;
    protected int dx, dy, dz;
    protected MutableHitBox newHitBox;
    protected HitBox oldHitBox;
    private MutableHitBox oldFluidList;
    private MutableHitBox newFluidList;
    private boolean failed;
    protected boolean collisionExplosion = false;
    private String failMessage;
    // Insertion ordered: Updates are applied in the order they were added
    protected Collection<UpdateCommand> updates = new LinkedHashSet<>();
    private Sound sound = null;
    private float volume = 0.0f;

    public TranslationTask(Craft c, World world, int dx, int dy, int dz) {
        this(c, world, dx, dy, dz, false);
    }

    /**
     * @param followCraftWorld true when this is a relative movement in the craft's
     *                         current world; false when the destination world is explicit
     */
    public TranslationTask(Craft c, World world, int dx, int dy, int dz, boolean followCraftWorld) {
        super(c);
        this.world = world;
        this.followCraftWorld = followCraftWorld;
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
        newHitBox = new SynchronizedBitmapHitBox();
        oldHitBox = c.getHitBox();
        oldFluidList = new BitmapHitBox(c.getFluidLocations());
        newFluidList = new SynchronizedBitmapHitBox();
    }

    @Override
    protected void execute() throws InterruptedException, ExecutionException {
        // A task may have waited in AsyncManager while another operation owned the craft.
        // Refresh its snapshots now, after the craft states of the movement have been reserved.
        oldHitBox = new SynchronizedBitmapHitBox(craft.getHitBox());
        oldFluidList = new BitmapHitBox(craft.getFluidLocations());
        newHitBox = new SynchronizedBitmapHitBox();
        newFluidList = new SynchronizedBitmapHitBox();
        if (followCraftWorld) {
            world = craft.getWorld();
        }

        //Check if there's anything to move
        if (oldHitBox.isEmpty())
            return;

        if (!beforeMovement())
            return;

        if (getCraft().getDisabled() && !canMoveWhileDisabled()) {
            fail(I18nSupport.getInternationalisedString("Translation - Failed Craft Is Disabled"));
            return;
        }
        //call event
        final CraftPreTranslateEvent preTranslateEvent = new CraftPreTranslateEvent(craft, dx, dy, dz, world);
        Bukkit.getServer().getPluginManager().callEvent(preTranslateEvent);
        if (preTranslateEvent.isCancelled()) {
            fail(preTranslateEvent.getFailMessage(), preTranslateEvent.isPlayingFailSound());
            return;
        }

        dx = preTranslateEvent.getDx();
        dy = preTranslateEvent.getDy();
        dz = preTranslateEvent.getDz();

        world = preTranslateEvent.getWorld();

        final int minY = oldHitBox.getMinY();
        final int maxY = oldHitBox.getMaxY();

        // proccess nether portals
        processAllNetherPortals();

        // ensure chunks are loaded only if world is different or change in location is
        // large
        Set<MovecraftChunk> chunksToLoad = ChunkManager.getChunks(oldHitBox, craft.getWorld());
        chunksToLoad.addAll(ChunkManager.getChunks(oldHitBox, world, dx, dy, dz));
        MovecraftChunk.addSurroundingChunks(chunksToLoad, 1);
        ChunkManager.checkChunks(chunksToLoad);
        if (!chunksToLoad.isEmpty())
            ChunkManager.syncLoadChunks(chunksToLoad).get();

        // Only modify dy when not switching worlds
        //Check if the craft is too high
        processHighCraft(minY, maxY);
        //Process gravity (must be same world too)
        if (processGravity())
            return;

        //Fail the movement if the craft is too high and if the craft is not explosive
        int maxHeightLimit = craft.getCraftProperties().get(PropertyKeys.MAX_HEIGHT_LIMIT, world);
        int minHeightLimit = craft.getCraftProperties().get(PropertyKeys.MIN_HEIGHT_LIMIT, world);
        if (dy > 0 && maxY + dy > maxHeightLimit
                && craft.getCraftProperties().get(PropertyKeys.COLLISION_EXPLOSION) <= 0F) {
            fail(I18nSupport.getInternationalisedString("Translation - Failed Craft hit height limit"));
            return;
        } else if (dy > 0 && maxY + dy > maxHeightLimit) { //If explosive and too high, set dy to 0
            dy = 0;
        } else if (minY + dy < minHeightLimit && dy < 0 && isMinHeightLimitFatal()
                && !craft.getCraftProperties().get(PropertyKeys.USE_GRAVITY)) {
            fail(I18nSupport.getInternationalisedString("Translation - Failed Craft hit minimum height limit"));
            return;
        } else if (minY + dy < minHeightLimit && dy < 0 && craft.getCraftProperties().get(PropertyKeys.USE_GRAVITY))
            dy = 0; //if a craft using gravity hits the minimum height limit, set dy = 0 instead of failing

        if (!(dy < 0 && dx == 0 && dz == 0) && !checkFuel()) {
            fail(I18nSupport.getInternationalisedString("Translation - Failed Craft out of fuel"));
            if (craft.getCraftProperties().get(PropertyKeys.SINK_WHEN_OUT_OF_FUEL)) {
                craft.setCruising(false, CraftStopCruiseEvent.Reason.CRAFT_SUNK);
                CraftManager.getInstance().sink(craft, CraftSinkEvent.SIMPLE_SINK_REASONS.OUT_OF_FUEL);
            }
            return;
        }


        final BlockSetProperty harvestBlocks = craft.getCraftProperties().get(PropertyKeys.HARVEST_BLOCKS);
        final List<MovecraftLocation> harvestedBlocks = new ArrayList<>();
        final BlockSetProperty harvesterBladeBlocks = craft.getCraftProperties().get(
                PropertyKeys.HARVESTER_BLADE_BLOCKS);
        final MutableHitBox collisionBox = new BitmapHitBox();
        for (MovecraftLocation oldLocation : oldHitBox) {
            final MovecraftLocation newLocation = oldLocation.translate(dx, dy, dz);
            //If the new location already exists in the old hitbox than this is unnecessary because a craft can't hit
            //itself
            if (world.equals(craft.getWorld()) && oldHitBox.contains(newLocation)) {
                newHitBox.add(newLocation);
                continue;
            }

            final Block testBlock = newLocation.toBukkit(world).getBlock();
            final NamespacedKey testMaterial = NamespacedIDUtil.getBlockID(testBlock);

            if (!withinWorldBorder(world, newLocation)) {
                fail(I18nSupport.getInternationalisedString(
                        "Translation - Failed Craft cannot pass world border")
                        + String.format(" @ %d,%d,%d", newLocation.getX(), newLocation.getY(), newLocation.getZ()));
                return;
            }

            boolean blockObstructed = isObstructedBy(testBlock, testMaterial);

            final Block blockTmp = oldLocation.toBukkit(craft.getWorld()).getBlock();
            NamespacedKey blockMatTmp = NamespacedIDUtil.getBlockID(blockTmp);
            boolean ignoreBlock = (
                    blockTmp.getType().isAir()
                    || craft.getCraftProperties().get(PropertyKeys.MOVE_BREAK_BLOCKS).contains(blockMatTmp)
            ) && blockObstructed;
            // air never obstructs anything (changed 4/18/2017 to prevent drilling machines)

            if (isHarvestingAllowed() && blockObstructed && !harvestBlocks.isEmpty() && harvestBlocks.contains(testMaterial)) {
                NamespacedKey tmpType = NamespacedIDUtil.getBlockID(oldLocation.toBukkit(craft.getWorld()).getBlock());
                if (harvesterBladeBlocks.size() > 0 && harvesterBladeBlocks.contains(tmpType)) {
                    blockObstructed = false;
                    harvestedBlocks.add(newLocation);
                }
            }

            // TODO: Fire CraftObstructedEvent and listen to the result of that

            if (blockObstructed) {
                collisionBox.add(newLocation);
                if (failsOnObstruction()) {
                    fail(String.format(I18nSupport.getInternationalisedString(
                                    "Translation - Failed Craft is obstructed") + " @ %d,%d,%d,%s",
                            newLocation.getX(), newLocation.getY(), newLocation.getZ(), testMaterial));
                    Bukkit.getServer().getPluginManager().callEvent(new CraftCollisionEvent(craft, collisionBox, world));
                    return;
                }
            } else if (!ignoreBlock)
                newHitBox.add(newLocation);
        }

        if (!oldFluidList.isEmpty()) {
            for (MovecraftLocation fluidLoc : oldFluidList) {
                newFluidList.add(fluidLoc.translate(dx, dy, dz));
            }
        }

        if (craft.getCraftProperties().get(PropertyKeys.FORBIDDEN_HOVER_OVER_BLOCKS).size() > 0 && !newHitBox.isEmpty()) {
            MovecraftLocation test = new MovecraftLocation(newHitBox.getMidPoint().getX(), newHitBox.getMinY(),
                    newHitBox.getMidPoint().getZ());
            test = test.translate(0, -1, 0);
            // If we are out of bounds, that is technically air, but then we would have an infinite loop, so stay in Y bounds
            while (test.toBukkit(world).getBlock().getType().isAir() && world.getMinHeight() >= test.getY()) {
                test = test.translate(0, -1, 0);
            }
            NamespacedKey testType = NamespacedIDUtil.getBlockID(test.toBukkit(world).getBlock());
            if (craft.getCraftProperties().get(PropertyKeys.FORBIDDEN_HOVER_OVER_BLOCKS).contains(testType)) {
                // Why is there no return here? Shouldnt there be one?
                fail(String.format(I18nSupport.getInternationalisedString("Translation - Failed Craft over block"),
                        testType.asString().toLowerCase().replace("_", " ")));
                return;
            }
        }
        //call event
        CraftTranslateEvent translateEvent = new CraftTranslateEvent(craft, oldHitBox, newHitBox, world);
        Bukkit.getServer().getPluginManager().callEvent(translateEvent);
        if (translateEvent.isCancelled()) {
            fail(translateEvent.getFailMessage(), translateEvent.isPlayingFailSound());
            return;
        }

        processCollisions(collisionBox);
        if (failed) {
            // A derived task decided that the craft can't move
            return;
        }

        // Update the reference location for trackedlocations. This is part of the updates, not done right now: The
        // result of this task is dropped if the craft's states were reset meanwhile, then nothing must have changed.
        updates.add(new CraftOriginUpdateCommand(craft, craft.getCraftOrigin().translate(dx, dy, dz), null));

        onCollisionsProcessed(collisionBox);

        if (!collisionBox.isEmpty()) {
            Bukkit.getServer().getPluginManager().callEvent(new CraftCollisionEvent(craft, collisionBox, world));
        }

        // TODO: Split into multiple updates maybe?
        updates.add(new CraftTranslateCommand(craft, new MovecraftLocation(dx, dy, dz), world));
        onMovementCalculated();

        //prevents torpedo and rocket pilots
        preventsTorpedoRocketsPilots();
        captureYield(harvestedBlocks);
    }

    // region Overridable behaviour
    // Craft specific behaviour is provided by subclasses, which are created by the craft itself.

    /**
     * Called at the beginning of the calculation, after the snapshots of the craft were refreshed and it is
     * known that the craft is not empty. May modify {@link #oldHitBox} and add {@link #updates}.
     *
     * @return false to end the task without moving the craft. In that case {@link #newHitBox} and the fluid list
     * are applied as they are, see {@link #stayInPlace()}
     */
    protected boolean beforeMovement() {
        return true;
    }

    /**
     * Makes the result of this task the current shape of the craft (as of {@link #oldHitBox}), without moving it.
     * To be used together with returning false from {@link #beforeMovement()}.
     */
    protected final void stayInPlace() {
        newHitBox = new SynchronizedBitmapHitBox(oldHitBox);
        newFluidList = new SynchronizedBitmapHitBox(oldFluidList);
    }

    /**
     * @return true if the craft may move although it is disabled
     */
    protected boolean canMoveWhileDisabled() {
        return false;
    }

    /**
     * @return true if hitting the minimum height limit while descending fails the movement (unless gravity is used)
     */
    protected boolean isMinHeightLimitFatal() {
        return true;
    }

    /**
     * @return true if gravity is applied to the craft (also requires the craft type to use gravity)
     */
    protected boolean isGravityEnabled() {
        return craft.getCraftProperties().get(PropertyKeys.USE_GRAVITY);
    }

    /**
     * @return true if the craft may harvest blocks
     */
    protected boolean isHarvestingAllowed() {
        return true;
    }

    /**
     * @param block the block at the destination
     * @param blockId the id of that block
     * @return true if the given block obstructs the craft
     */
    protected boolean isObstructedBy(@NotNull Block block, @NotNull NamespacedKey blockId) {
        return !block.getType().isAir()
                && !craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(blockId);
    }

    /**
     * @return true if an obstruction fails the movement, false if the obstructing blocks are collected as collisions
     */
    protected boolean failsOnObstruction() {
        return craft.getCraftProperties().get(PropertyKeys.COLLISION_EXPLOSION) <= 0F;
    }

    protected boolean isCollisionExplosionReady() {
        return System.currentTimeMillis() - craft.getOrigPilotTime() > craft.getCraftProperties().get(PropertyKeys.EXPLOSION_ARMING_TIME);
    }

    /**
     * Handles the blocks the craft collided with. Default: collision explosions.
     *
     * @param collisionBox the destination locations that obstructed the craft
     */
    protected void processCollisions(@NotNull MutableHitBox collisionBox) {
        if (!((craft.getCraftProperties().get(PropertyKeys.COLLISION_EXPLOSION) > 0F)
                && isCollisionExplosionReady())) {
            return;
        }
        // TODO: Rework! Collect all explosion positions first, ignore the ones within the craft if we are not allowed to explode internally. Then calculate the center if focused is to be used
        Craft parentCraft = null;
        if (craft instanceof SubCraft) {
            parentCraft = ((SubCraft) craft).getParent();
        }
        for (MovecraftLocation location : collisionBox) {
            if (parentCraft != null && parentCraft.getHitBox().contains(location)
               && !parentCraft.getCraftProperties().get(PropertyKeys.ALLOW_INTERNAL_EXPLOSION)) {
                //Prevents CollisionExplosion crafts from exploding inside the craft.
                break;
            }
            float explosionForce;
            if (location.getY() < craft.getWaterLine()) {
                explosionForce = craft.getCraftProperties().get(PropertyKeys.UNDERWATER_COLLISION_EXPLOSION);
            }
            else {
                explosionForce = craft.getCraftProperties().get(PropertyKeys.COLLISION_EXPLOSION);
            }
            boolean incendiary = craft.getCraftProperties().get(PropertyKeys.INCENDIARY_ON_CRASH);
            if (craft.getCraftProperties().get(PropertyKeys.FOCUSED_EXPLOSION)) {
                explosionForce *= Math.min(oldHitBox.size(), craft.getCraftProperties().get(PropertyKeys.MAX_SIZE));
            }
            Location oldLocation = location.translate(-dx, -dy, -dz).toBukkit(craft.getWorld());
            Location newLocation = location.toBukkit(world);
            if (!oldLocation.getBlock().getType().isAir()) {
                CraftCollisionExplosionEvent e = new CraftCollisionExplosionEvent(craft,
                        newLocation, oldLocation, craft.getWorld());
                e.getUpdatesToRun().add(new ExplosionUpdateCommand(newLocation, explosionForce, incendiary));
                Bukkit.getServer().getPluginManager().callEvent(e);
                if (!e.isCancelled()) {
                    updates.addAll(e.getUpdatesToRun());
                    collisionExplosion = true;
                }
            }
            if (craft.getCraftProperties().get(PropertyKeys.FOCUSED_EXPLOSION)) {
                // don't handle any further collisions if it is set to focusedexplosion
                break;
            }
        }
    }

    /**
     * Called after the collisions were processed and the craft origin was updated, before the collision event.
     * Default: nothing.
     *
     * @param collisionBox the destination locations that obstructed the craft
     */
    protected void onCollisionsProcessed(@NotNull MutableHitBox collisionBox) {
    }

    /**
     * Called once the movement is calculated and the {@link CraftTranslateCommand} was added to the updates. Updates
     * added here are applied after the craft was moved. Default: nothing.
     */
    protected void onMovementCalculated() {
    }

    /**
     * @return true if entities on the craft are moved along with it
     */
    protected boolean shouldMoveEntities() {
        return craft.getCraftProperties().get(PropertyKeys.CAN_MOVE_ENTITIES);
    }

    /**
     * Called instead of moving entities when {@link #shouldMoveEntities()} is false.
     * Default: schedules a release of the craft.
     */
    protected void onEntityMovementSkipped() {
        // add releaseTask without playermove to manager
        CraftManager.getInstance().addReleaseTask(craft);
    }
    // endregion

    // TODO: Rename, this just moves the entities
    // TODO: Add type whitelist or tag to crafttypes
    private void preventsTorpedoRocketsPilots() {
        if (!shouldMoveEntities()) {
            onEntityMovementSkipped();
            return;
        }

        Location midpoint = new Location(
                craft.getWorld(),
                (oldHitBox.getMaxX() + oldHitBox.getMinX()) / 2.0,
                (oldHitBox.getMaxY() + oldHitBox.getMinY()) / 2.0,
                (oldHitBox.getMaxZ() + oldHitBox.getMinZ()) / 2.0);

        Set<Entity> entitiesToTeleport = new HashSet<>();

        for (Entity entity : craft.getWorld().getNearbyEntities(midpoint,
                oldHitBox.getXLength() / 2.0 + 1,
                oldHitBox.getYLength() / 2.0 + 2,
                oldHitBox.getZLength() / 2.0 + 1
        )) {

            // Do not move moving projectiles
            if (entity instanceof Projectile projectile) {
                if (!projectile.isOnGround()) {
                    Vector velocity = entity.getVelocity();
                    if (entity instanceof Fireball fireball) {
                        velocity = fireball.getAcceleration();
                    }
                    if (Math.abs(velocity.lengthSquared()) >= 0.025) {
                        continue;
                    }
                }
            }

            // TNT special check
            // DO NOT move moving tnt
            // Velocity in water: [0.0, 0.0, 0.05]
            if (entity instanceof TNTPrimed tntPrimed) {
                // If it is on the ground it is most likely in our cannon, so then we don't need to check, then it is allowed to move
                if (!tntPrimed.isOnGround()) {
                    // It is not on the ground
                    // It's velocity is slightly faster then when travelling in water (0.0025)
                    // Velocity when pushed by a single tnt: [0, 0,0, 0.16] => 0.0256
                    if (tntPrimed.getVelocity().lengthSquared() > 0.0512) {
                        continue;
                    }
                }
            }

            final boolean isEntityAlwaysMoved = (
                    entity instanceof Player
                    || Settings.alwaysMovedEntities.contains(entity.getType().getKey())
            );

            final int craftSize = craft.getHitBox().size();

            // Do not drag along other pilots pretty please
            if (isEntityAlwaysMoved) {
                boolean skip = false;
                // Player => Check for other craft
                for (Craft craftTmp : MathUtils.craftsNearLocFast(CraftManager.getInstance().getCraftsInWorld(entity.getWorld()), entity.getLocation())) {
                    if (craftTmp == craft) {
                        continue;
                    }
                    // Playerspecific check
                    if (craftTmp instanceof PilotedCraft pilotedCraft && pilotedCraft.getPilotEntity() == entity) {
                        // Only skip, if the found craft is smaller
                        if (craft instanceof  PilotedCraft pilotedCraft1 && pilotedCraft1.getPilotEntity() == entity) {
                            // Squadron or subskiff moving, can be ignored
                        } else {
                            int sizeTmp = craftTmp.getHitBox().size();
                            if (sizeTmp < craftSize) {
                                skip = true;
                                break;
                            }
                        }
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
                // DO NOT MOVE THIS ENTITY
                if (skip) {
                    continue;
                }
            }

            if (entity.getType() == EntityType.PLAYER) {
                CraftTeleportEntityEvent e = new CraftTeleportEntityEvent(craft, entity);
                Bukkit.getServer().getPluginManager().callEvent(e);
                if (e.isCancelled())
                    continue;

                entitiesToTeleport.add(entity);
                continue;
            }

            if (
                    craft.getCraftProperties().get(PropertyKeys.ONLY_MOVE_PLAYERS)
                    && !isEntityAlwaysMoved
            ) {
                continue;
            }

            CraftTeleportEntityEvent e = new CraftTeleportEntityEvent(craft, entity);
            Bukkit.getServer().getPluginManager().callEvent(e);
            if (e.isCancelled())
                continue;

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
            EntityUpdateCommand entityUpdateCommand = new EntityUpdateCommand(entity, dx, dy, dz, 0, 0, world);
            updates.add(entityUpdateCommand);
        }
    }

    /**
     *
     * @return True if failed, false otherwise
     */
    private boolean processGravity() {
        //Process gravity (must be same world too)
        if (!world.equals(craft.getWorld()) || !isGravityEnabled()) {
            return false;
        }

        int incline = inclineCraft(oldHitBox);
        if (incline > 0) {
            boolean tooSteep = craft.getCraftProperties().get(PropertyKeys.GRAVITY_INCLINE_DISTANCE) > -1
                    && incline > craft.getCraftProperties().get(PropertyKeys.GRAVITY_INCLINE_DISTANCE);
            if (tooSteep && craft.getCraftProperties().get(PropertyKeys.COLLISION_EXPLOSION) <= 0F) {
                fail(I18nSupport.getInternationalisedString("Translation - Failed Incline too steep"));
                return true;
            }
            dy = tooSteep ? 0 : incline;
            return false;
        }

        if (isOnGround(oldHitBox)) {
            return false;
        }

        if (craft.getCraftProperties().get(PropertyKeys.CAN_HOVER)) {
            MovecraftLocation midPoint = oldHitBox.getMidPoint();
            int centreMinY = oldHitBox.getMinYAt(midPoint.getX(), midPoint.getZ());
            int groundY = centreMinY;
            World w = craft.getWorld();

            while (groundY - 1 >= w.getMinHeight()
                    && (w.getBlockAt(midPoint.getX(), groundY - 1, midPoint.getZ()).getType().isAir()
                    || craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(
                    NamespacedIDUtil.getBlockID(w.getBlockAt(midPoint.getX(), groundY - 1, midPoint.getZ()))))) {
                groundY--;
            }

            if (centreMinY - groundY > craft.getCraftProperties().get(PropertyKeys.HOVER_LIMIT))
                dy = -1;
            return false;
        }

        dy = dropDistance(oldHitBox);
        return false;
    }

    private void processAllNetherPortals() throws ExecutionException, InterruptedException {
        // proccess nether portals
        if (!Settings.CraftsUseNetherPortals
                || craft.getWorld().getEnvironment() == Environment.THE_END
                || !world.equals(craft.getWorld())) {
            return;
        }

        // ensure chunks are loaded for portal checking only if change in location is
        // large
        Set<MovecraftChunk> chunksToLoad = ChunkManager.getChunks(oldHitBox, world, dx, dy, dz);
        MovecraftChunk.addSurroundingChunks(chunksToLoad, 2);
        ChunkManager.checkChunks(chunksToLoad);
        if (!chunksToLoad.isEmpty())
            ChunkManager.syncLoadChunks(chunksToLoad).get();

        for (MovecraftLocation oldLocation : oldHitBox) {
            Location location = oldLocation.translate(dx, dy, dz).toBukkit(craft.getWorld());
            Block block = craft.getWorld().getBlockAt(location);

            if (block.getType() != Material.NETHER_PORTAL) {
                continue;
            }

            if (processNetherPortal(block)) {
                sound = Sound.BLOCK_PORTAL_TRAVEL;
                volume = 0.25f;
                break;
            }

        }
    }

    private void processHighCraft(int minY, int maxY) {
        // Only modify dy when not switching worlds
        // Check if the craft is too high
        boolean sameWorld = world.equals(craft.getWorld());
        CraftProperties craftType = craft.getCraftProperties();
        if (!sameWorld) {
            return;
        }

        if (craftType.get(PropertyKeys.MAX_HEIGHT_LIMIT, craft.getWorld()) < craft.getHitBox().getMinY()) {
            dy = Math.min(dy, -1);
            return;
        }
        final int perWorldMaxHeighAboveGround = craftType.get(PropertyKeys.MAX_HEIGHT_ABOVE_GROUND, world);
        // world == craft.world
        if (perWorldMaxHeighAboveGround <= 0) {
            return;
        }

        final MovecraftLocation middle = oldHitBox.getMidPoint();
        int testY;

        for (testY = minY; testY > world.getMinHeight(); testY--) {
            if (!craft.getWorld().getBlockAt(middle.getX(), testY - 1, middle.getZ()).getType().isAir()) {
                break;
            }
        }

        if (maxY - testY > perWorldMaxHeighAboveGround)
            dy = Math.min(dy, -1);
    }

    protected void fail(@NotNull String failMessage) {
        fail(failMessage, true);
    }

    protected void fail(@NotNull String message, boolean playSound) {
        failed = true;
        failMessage = message;
        if (craft.getDisabled()) {
            craft.getAudience().playSound(net.kyori.adventure.sound.Sound.sound(Key.key("entity.iron_golem.death"), net.kyori.adventure.sound.Sound.Source.NEUTRAL, 5.0f, 5.0f));
            return;
        }
        if (!playSound) {
            return;
        }
        var object = craft.getCraftProperties().get(PropertyKeys.COLLISION_SOUND);
        object.play(craft.getAudience());
    }

    private static final MovecraftLocation[] SHIFTS = {
            new MovecraftLocation(1, 0, 0),
            new MovecraftLocation(-1, 0, 0),
            new MovecraftLocation(0, 0, 1),
            new MovecraftLocation(0, 0, -1)};

    private boolean checkChests(Material mBlock, MovecraftLocation newLoc) {
        for (MovecraftLocation shift : SHIFTS) {
            MovecraftLocation aroundNewLoc = newLoc.add(shift);
            Material testMaterial = craft.getWorld().getBlockAt(aroundNewLoc.getX(), aroundNewLoc.getY(), aroundNewLoc.getZ()).getType();
            if (testMaterial.equals(mBlock) && !oldHitBox.contains(aroundNewLoc)) {
                return true;
            }
        }
        return false;
    }

    private static final List<ItemStack> YIELD_TOOLS = new ArrayList<>();
    static {
        try {
            List<Material> toolMaterials = new ArrayList<>();
            toolMaterials.add(Material.DIAMOND_PICKAXE);
            toolMaterials.add(Material.DIAMOND_SHOVEL);
            toolMaterials.add(Material.DIAMOND_AXE);
            toolMaterials.add(Material.DIAMOND_SWORD);
            toolMaterials.add(Material.SHEARS);

            for (Material m : toolMaterials) {
                YIELD_TOOLS.add(new ItemStack(m));
            }
            for (Material m : toolMaterials) {
                ItemStack temp = new ItemStack(m);
                if (!Enchantment.SILK_TOUCH.canEnchantItem(temp))
                    continue;

                temp.addEnchantment(Enchantment.SILK_TOUCH, 1);
                YIELD_TOOLS.add(temp);
            }
        }
        catch (Exception e) {
            e.printStackTrace();
        }
    }

    private @NotNull List<ItemStack> getDrops(@NotNull Block b) {
        List<ItemStack> result = new ArrayList<>();
        for (ItemStack tool : YIELD_TOOLS) {
            result.addAll(b.getDrops(tool));
            if (!result.isEmpty())
                break;
        }

        if (b.getState() instanceof InventoryHolder) {
            BlockState state = b.getState();

            Inventory temp;
            if (state instanceof Chest) {
                temp = ((Chest) state).getBlockInventory();
            } else {
                temp = ((InventoryHolder) state).getInventory();
            }
            result.addAll(Arrays.asList(temp.getContents()));
        }

        return result;
    }

    // Used by harvest blocks
    private void captureYield(@NotNull List<MovecraftLocation> harvestedBlocks) {
        if (harvestedBlocks.isEmpty()) {
            return;
        }
        ArrayList<Inventory> chests = new ArrayList<>();
        //find chests
        for (MovecraftLocation loc : oldHitBox) {
            Block block = craft.getWorld().getBlockAt(loc.getX(), loc.getY(), loc.getZ());
            if (Tags.CHESTS.contains(block.getType()))
                chests.add(((InventoryHolder) (block.getState())).getInventory());
        }

        for (MovecraftLocation harvestedBlock : harvestedBlocks) {
            Block block = craft.getWorld().getBlockAt(harvestedBlock.getX(), harvestedBlock.getY(), harvestedBlock.getZ());
            List<ItemStack> drops = getDrops(block);

            //call event
            final ItemHarvestEvent harvestEvent = new ItemHarvestEvent(craft, drops, harvestedBlock.toBukkit(craft.getWorld()));
            Bukkit.getServer().getPluginManager().callEvent(harvestEvent);
            for (ItemStack drop : drops) {
                ItemStack retStack = putInToChests(drop, chests);
                if (retStack != null)
                    //drop items on position
                    updates.add(new ItemDropUpdateCommand(new Location(craft.getWorld(), harvestedBlock.getX(), harvestedBlock.getY(), harvestedBlock.getZ()), retStack));
            }
        }
    }

    // TODO: Rework, this is too hardcoded to vanilla
    private boolean processNetherPortal(@NotNull Block block) {

        int portalX = 0;
        int portalZ = 0;
        Location portalNegCorner = new Location(block.getWorld(), 0, 0, 0);
        Location portalPosCorner = new Location(block.getWorld(), 0, 0, 0);
        if (block.getData() == 2) portalZ = 1;
        else portalX = 1;

        Material testMaterial = null;
        int testX = block.getX();
        int testY = block.getY();
        int testZ = block.getZ();

        // find lowest x or z
        do {
            testX -= portalX;
            testZ -= portalZ;
            testMaterial = block.getWorld().getBlockAt(testX, testY, testZ).getType();
        } while (testMaterial == Material.NETHER_PORTAL);
        portalNegCorner.setX(testX + portalX);
        portalNegCorner.setZ(testZ + portalZ);

        testX = block.getX();
        testZ = block.getZ();

        // find highest x or z
        do {
            testX += portalX;
            testZ += portalZ;
            testMaterial = block.getWorld().getBlockAt(testX, testY, testZ).getType();
        } while (testMaterial == Material.NETHER_PORTAL);
        portalPosCorner.setX(testX - portalX);
        portalPosCorner.setZ(testZ - portalZ);

        testX = block.getX();
        testZ = block.getZ();

        // find lowest y
        do {
            testY -= 1;
            testMaterial = block.getWorld().getBlockAt(testX, testY, testZ).getType();
        } while (testMaterial == Material.NETHER_PORTAL);
        portalNegCorner.setY(testY + 1);

        testY = block.getY();

        // find highest y
        do {
            testY += 1;
            testMaterial = block.getWorld().getBlockAt(testX, testY, testZ).getType();
        } while (testMaterial == Material.NETHER_PORTAL);
        portalPosCorner.setY(testY - 1);

        if (portalX == 1) { // if portal is on x axis fail if craft x length does not fit in portal
            if (oldHitBox.getMinX() + dx < portalNegCorner.getBlockX())
                return false;
            if (oldHitBox.getMaxX() + dx > portalPosCorner.getBlockX())
                return false;
        } else { // if portal is on z axis fail if craft z length does not fit in portal
            if (oldHitBox.getMinZ() + dz < portalNegCorner.getBlockZ())
                return false;
            if (oldHitBox.getMaxZ() + dz > portalPosCorner.getBlockZ())
                return false;
        }

        // fail if craft y length does not fit in portal
        if (oldHitBox.getMinY() + dy < portalNegCorner.getBlockY())
            return false;
        if (oldHitBox.getMaxY() + dy > portalPosCorner.getBlockY())
            return false;

        String worldName = craft.getWorld().getName();
        double scaleFactor = 1.0;
        if (craft.getWorld().getEnvironment() == Environment.NETHER) { // if in nether
            world = Bukkit.getWorld(worldName.substring(0, worldName.length() - 7)); // remove _nether from world name
            scaleFactor = 8.0;
        } else { // if in overworld
            world = Bukkit.getWorld(worldName += "_nether"); // add _nether to world name
            scaleFactor = 0.125;
        }

        // scale destination x and z based on negative most corner of portal
        int scaleDx = (int) (portalNegCorner.getBlockX() * scaleFactor - portalNegCorner.getBlockX());
        int scaleDz = (int) (portalNegCorner.getBlockZ() * scaleFactor - portalNegCorner.getBlockZ());
        dx += scaleDx;
        dz += scaleDz;

        MovecraftLocation midpoint = oldHitBox.getMidPoint();
        if (portalX == 0) { // if portal is facing x axis
            if (midpoint.getX() < block.getX()) { // craft is on negative side of portal
                dx += oldHitBox.getXLength() + 1;
            } else { // craft is on positive side of portal
                dx -= oldHitBox.getXLength() + 1;
            }
        } else { // if portal is facing z axis
            if (midpoint.getZ() < block.getZ()) { // craft is on negative side of portal
                dz += oldHitBox.getZLength() + 1;
            } else { // craft is on positive side of portal
                dz -= oldHitBox.getZLength() + 1;
            }
        }

        return true;

    }

    // Used by harvest blocks
    private ItemStack putInToChests(ItemStack stack, ArrayList<Inventory> inventories) {
        if (stack == null)
            return null;
        if (inventories == null || inventories.isEmpty())
            return stack;
        for (Inventory inv : inventories) {
            int capacity = 0;
            for (ItemStack itemStack : inv) {
                if (itemStack == null || itemStack.getType().isAir()) {
                    capacity += stack.getMaxStackSize();
                } else if (itemStack.isSimilar(stack)) {
                    capacity += stack.getMaxStackSize() - itemStack.getAmount();
                }
            }
            if (stack.getAmount() > capacity) {
                ItemStack tempItem = stack.clone();
                tempItem.setAmount(capacity);
                stack.setAmount(stack.getAmount() - capacity);
                inv.addItem(tempItem);
            } else {
                inv.addItem(stack);
                return null;
            }

        }
        return stack;
    }

    private MovecraftLocation surfaceLoc(MovecraftLocation ml) {
        MovecraftLocation surfaceLoc = ml;
        NamespacedKey testType;
        Block testBlock;
        do {
            surfaceLoc = surfaceLoc.translate(0, 1, 0);
            testBlock = surfaceLoc.toBukkit(craft.getWorld()).getBlock();
            testType = NamespacedIDUtil.getBlockID(testBlock);
        } while ((!testBlock.getType().isAir() &&
                !craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(testType) &&
                !oldHitBox.contains(surfaceLoc)) &&
                surfaceLoc.getY() + 1 < craft.getCraftProperties().get(PropertyKeys.MAX_HEIGHT_LIMIT, craft.getWorld()));
        return surfaceLoc;
    }

    private int inclineCraft(HitBox hitBox) {
        if (isOnGround(hitBox) && dy < 0) {
            dy = 0;
        }
        // TODO: Use a offset hitbox
        MutableHitBox collisionBox = new BitmapHitBox();
        for (MovecraftLocation ml : hitBox) {
            MovecraftLocation nl = ml.translate(dx, dy, dz);
            if (hitBox.contains(nl))
                continue;
            collisionBox.add(nl);
        }

        int elevation = 0;
        for (MovecraftLocation ml : collisionBox) {
            final Block testBlock = ml.toBukkit(craft.getWorld()).getBlock();
            NamespacedKey testType = NamespacedIDUtil.getBlockID(testBlock);
            if (testBlock.getType().isAir() ||
                    craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(testType) ||
                    (craft.getCraftProperties().get(PropertyKeys.HARVEST_BLOCKS).contains(testType) &&
                            craft.getCraftProperties().get(PropertyKeys.HARVESTER_BLADE_BLOCKS).contains(NamespacedIDUtil.getBlockID(ml.translate(-dx, -dy, -dz).toBukkit(craft.getWorld()).getBlock())))) {
                continue;
            }
            MovecraftLocation surfaceLoc = surfaceLoc(ml);
            if (elevation < surfaceLoc.subtract(ml).getY()) {
                elevation = surfaceLoc.subtract(ml).getY();
            }

        }
        if (elevation == 0) {
            return 0;
        }
        MutableHitBox movedCollBox = new BitmapHitBox();
        for (MovecraftLocation ml : collisionBox) {
            movedCollBox.add(ml.translate(0, elevation, 0));

        }
        return movedCollBox.getMinY() - hitBox.getMinY();
    }

    private int dropDistance(HitBox hitBox) {
        MutableHitBox bottomLocs = new BitmapHitBox();
        MovecraftLocation corner1 = new MovecraftLocation(hitBox.getMinX(), 0, hitBox.getMinZ());
        MovecraftLocation corner2 = new MovecraftLocation(hitBox.getMaxX(), 0, hitBox.getMaxZ());
        for (MovecraftLocation location : new SolidHitBox(corner1, corner2)) {
            int test = hitBox.getMinYAt(location.getX(), location.getZ());
            if (test == -1) {
                continue;
            }
            bottomLocs.add(new MovecraftLocation(location.getX(), test, location.getZ()));
        }
        int dropDistance = 0;

        int minHeightLimit = craft.getCraftProperties().get(PropertyKeys.MIN_HEIGHT_LIMIT, craft.getWorld());
        var passthroughBlocks = craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS);
        var harvestBlocks = craft.getCraftProperties().get(PropertyKeys.HARVEST_BLOCKS);
        var harvestBladeBlocks = craft.getCraftProperties().get(PropertyKeys.HARVESTER_BLADE_BLOCKS);
        do {
            boolean hitGround = false;

            for (MovecraftLocation ml : bottomLocs) {
                final MovecraftLocation translated = ml.translate(dx, dy, dz);
                // This has to be subtracted by one, or non-passthrough blocks will be within the y drop path
                //   obstructing the craft
                MovecraftLocation dropped = translated.translate(0, dropDistance - 1, 0);
                Block testBlock = dropped.toBukkit(craft.getWorld()).getBlock();
                NamespacedKey testType = NamespacedIDUtil.getBlockID(testBlock);
                hitGround = !testBlock.getType().isAir(); // Not air
                hitGround &= !passthroughBlocks.contains(testType); // Not a passthrough block
                hitGround &= !hitBox.contains(dropped); // Not part of the craft
                if (minHeightLimit == translated.translate(0, dropDistance + 1, 0).getY())
                    hitGround = true; // Don't let the craft fall below the min height limit
                if (harvestBlocks.contains(testType)
                        && harvestBladeBlocks.contains(ml.toBukkit(craft.getWorld()).getBlock().getType()))
                    hitGround = false; // Allow gravity to harvest blocks on the way down

                if (hitGround) {
                    break;
                }
            }
            if (hitGround) {
                break;
            }
            dropDistance--;

        } while (dropDistance > craft.getCraftProperties().get(PropertyKeys.GRAVITY_DROP_DISTANCE));

        return dropDistance;
    }

    private boolean isOnGround(HitBox hitBox) {
        MutableHitBox bottomLocs = new BitmapHitBox();
        MutableHitBox translatedBottomLocs = new BitmapHitBox();
        if (hitBox.getMinY() <= craft.getCraftProperties().get(PropertyKeys.MIN_HEIGHT_LIMIT, craft.getWorld())) {
            return true;
        }
        MovecraftLocation corner1 = new MovecraftLocation(hitBox.getMinX(), 0, hitBox.getMinZ());
        MovecraftLocation corner2 = new MovecraftLocation(hitBox.getMaxX(), 0, hitBox.getMaxZ());
        for (MovecraftLocation location : new SolidHitBox(corner1, corner2)) {
            int test = hitBox.getMinYAt(location.getX(), location.getZ());
            if (test == -1) {
                continue;
            }
            bottomLocs.add(new MovecraftLocation(location.getX(), test, location.getZ()));
        }

        boolean bottomLocsOnGround = false;
        for (MovecraftLocation bottomLoc : bottomLocs) {
            translatedBottomLocs.add(bottomLoc.translate(dx, dy, dz));
            final Block testBlock = bottomLoc.translate(0, -1, 0).toBukkit(craft.getWorld()).getBlock();
            NamespacedKey testType = NamespacedIDUtil.getBlockID(testBlock);
            //If the lowest part of the bottom locs touch the ground, return true anyways
            if (testBlock.getType().isAir())
                continue;
            else if (craft.getCraftProperties().get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(testType))
                continue;
            else if (craft.getCraftProperties().get(PropertyKeys.HARVEST_BLOCKS).contains(testType) && craft.getCraftProperties().get(PropertyKeys.HARVESTER_BLADE_BLOCKS).contains(NamespacedIDUtil.getBlockID(bottomLoc.toBukkit(craft.getWorld()).getBlock())))
                continue;

            bottomLocsOnGround = true;
        }
        boolean translatedBottomLocsInAir = true;
        for (MovecraftLocation translatedBottomLoc : translatedBottomLocs) {
            MovecraftLocation beneath = translatedBottomLoc.translate(0, -1, 0);
            final Block testBlock = beneath.toBukkit(craft.getWorld()).getBlock();
            NamespacedKey testType = NamespacedIDUtil.getBlockID(testBlock);
            final CraftProperties type = craft.getCraftProperties();
            if (hitBox.contains(beneath) ||
                    bottomLocs.contains(beneath) ||
                    testBlock.getType().isAir() ||
                    type.get(PropertyKeys.PASSTHROUGH_BLOCKS).contains(testType) ||
                    (type.get(PropertyKeys.HARVEST_BLOCKS).contains(testType) && type.get(PropertyKeys.HARVESTER_BLADE_BLOCKS).contains(NamespacedIDUtil.getBlockID(translatedBottomLoc.translate(-dx, -dy, -dz).toBukkit(craft.getWorld()).getBlock())))) {
                continue;
            }
            translatedBottomLocsInAir = false;
            break;
        }
        if (Settings.Debug) {
            final Logger log = Movecraft.getInstance().getLogger();
            log.info("Translated bottom locs in air: " + translatedBottomLocsInAir);
            log.info("Bottom locs on ground: " + bottomLocsOnGround);
        }
        if (dy > 0) {
            return bottomLocsOnGround && translatedBottomLocsInAir;
        }
        return !translatedBottomLocsInAir;
    }

    public boolean failed() {
        return failed;
    }

    public String getFailMessage() {
        return failMessage;
    }

    public MutableHitBox getNewHitBox() {
        return newHitBox;
    }

    public MutableHitBox getNewFluidList() {
        return newFluidList;
    }

    public Collection<UpdateCommand> getUpdates() {
        return updates;
    }

    public int getDx() {
        return dx;
    }

    public int getDy() {
        return dy;
    }

    public int getDz() {
        return dz;
    }

    public boolean isCollisionExplosion() {
        return collisionExplosion;
    }
}
