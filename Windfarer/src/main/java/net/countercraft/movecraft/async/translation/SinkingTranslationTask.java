package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.Movecraft;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.CraftManager;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.events.CraftReleaseEvent;
import net.countercraft.movecraft.mapUpdater.update.ExplosionUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.FallingBlockUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.RemoveBlocksUpdateCommand;
import net.countercraft.movecraft.util.Tags;
import net.countercraft.movecraft.util.hitboxes.BitmapHitBox;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import net.countercraft.movecraft.util.hitboxes.SynchronizedBitmapHitBox;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Translation of a sinking craft: Falls through fall-through blocks, crumbles on collision and ignores
 * gravity, harvesting and the disabled state.
 */
public class SinkingTranslationTask extends TranslationTask {

    /**
     * Locations of blocks which this task removes from the craft and the world (disintegration, bottom layer).
     * The world still contains them while the movement is calculated, but they must not obstruct the craft.
     */
    private final Set<MovecraftLocation> removedLocations = new HashSet<>();
    private final List<RemoveBlocksUpdateCommand> removeCommands = new ArrayList<>();

    public SinkingTranslationTask(Craft c, World world, int dx, int dy, int dz, boolean followCraftWorld) {
        super(c, world, dx, dy, dz, followCraftWorld);
    }

    @Override
    protected boolean requiresFuel() {
        return false;
    }

    @Override
    protected boolean canMoveWhileDisabled() {
        return true;
    }

    @Override
    protected boolean isMinHeightLimitFatal() {
        return false;
    }

    @Override
    protected boolean isGravityEnabled() {
        return false;
    }

    @Override
    protected boolean isHarvestingAllowed() {
        return false;
    }

    @Override
    protected boolean isObstructedBy(@NotNull Block block, @NotNull NamespacedKey blockId) {
        if (!removedLocations.isEmpty()
                && removedLocations.contains(new MovecraftLocation(block.getX(), block.getY(), block.getZ()))) {
            // Is replaced by air by the updates of this task, before the craft moves
            return false;
        }
        return !Tags.FALL_THROUGH_BLOCKS.contains(block.getType());
    }

    @Override
    protected boolean failsOnObstruction() {
        return false;
    }

    @Override
    protected boolean shouldMoveEntities() {
        return super.shouldMoveEntities() && !craft.getCraftProperties().get(PropertyKeys.ONLY_MOVE_PLAYERS);
    }

    @Override
    protected void onEntityMovementSkipped() {
        // A sinking craft is never released because of this
    }

    @Override
    protected boolean beforeMovement() {
        if (oldHitBox.getMinY() <= world.getMinHeight()) {
            removeBottomLayer();
        }
        if (oldHitBox.isEmpty()) {
            // Nothing left, the craft is released by the sinking process
            stayInPlace();
            return false;
        }
        return true;
    }

    @Override
    protected void onMovementCalculated() {
        // The removal runs before the movement, but has to know how far the craft moved
        final MovecraftLocation displacement = new MovecraftLocation(dx, dy, dz);
        for (RemoveBlocksUpdateCommand command : removeCommands) {
            command.setDisplacement(displacement);
        }
    }

    /**
     * The craft reached the bottom of the world: The lowest layer falls out of the world.
     */
    private void removeBottomLayer() {
        final World craftWorld = craft.getWorld();
        final int bottomY = oldHitBox.getMinY();
        final double chance = craft.getCraftProperties().get(PropertyKeys.FALL_OUT_OF_WORLD_BLOCK_CHANCE);

        final List<MovecraftLocation> bottomLayer = new ArrayList<>();
        for (MovecraftLocation location : oldHitBox) {
            if (location.getY() != bottomY) {
                continue;
            }
            if (chance > 0.0D && ThreadLocalRandom.current().nextDouble() <= chance) {
                // Before the block is removed
                updates.add(new FallingBlockUpdateCommand(craftWorld, location));
            }
            bottomLayer.add(location);
        }
        removeBlocks(bottomLayer);
    }

    /**
     * Removes the blocks from the craft and the world with the updates of this task, the hitbox of the craft is
     * adjusted by them too. The calculation of this task treats them as removed from now on (see {@link #oldHitBox}).
     * The world still contains them until the updates ran, so they do not obstruct the craft (see
     * {@link #isObstructedBy}). The craft can therefore move in the same tick.
     */
    protected final void removeBlocks(@NotNull Collection<MovecraftLocation> locations) {
        if (locations.isEmpty()) {
            return;
        }
        final RemoveBlocksUpdateCommand command = new RemoveBlocksUpdateCommand(craft, locations);
        removeCommands.add(command);
        removedLocations.addAll(locations);
        updates.add(command);
        final MutableHitBox remaining = new BitmapHitBox(oldHitBox);
        remaining.removeAll(locations);
        oldHitBox = new SynchronizedBitmapHitBox(remaining);
    }

    /**
     * @return true if the craft stops sinking as soon as it collides with anything that is not another craft
     */
    protected boolean isGentleSinking() {
        return craft.getCraftProperties().get(PropertyKeys.GENTLE_SINKING);
    }

    private boolean collidesWithNonCraft(@NotNull MutableHitBox collisionBox) {
        final Set<Craft> otherCrafts = new HashSet<>(CraftManager.getInstance().getCraftsInWorld(world));
        otherCrafts.remove(craft);
        for (MovecraftLocation location : collisionBox) {
            boolean partOfOtherCraft = false;
            for (Craft other : otherCrafts) {
                if (other.getHitBox().contains(location)) {
                    partOfOtherCraft = true;
                    break;
                }
            }
            if (!partOfOtherCraft) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void processCollisions(@NotNull MutableHitBox collisionBox) {
        if (isGentleSinking() && !collisionBox.isEmpty() && collidesWithNonCraft(collisionBox)) {
            // Don't pancake: stop sinking here and let go of the craft
            fail("Sinking - Landed gently", false);
            Bukkit.getScheduler().runTask(Movecraft.getInstance(),
                    () -> CraftManager.getInstance().release(craft, CraftReleaseEvent.Reason.SUNK, false));
            return;
        }
        // do not switch world if sinking
        List<MovecraftLocation> air = new ArrayList<>();
        for (MovecraftLocation location : oldHitBox) {
            if (location.toBukkit(craft.getWorld()).getBlock().getType().isAir()) {
                air.add(location.translate(dx, dy, dz));
            }
        }
        newHitBox.removeAll(air);
        // Removes all positions from newHitBox that are also part of collisionBox and oldHitBox
        for (MovecraftLocation location : collisionBox) {
            if (craft.getCraftProperties().get(PropertyKeys.EXPLODE_ON_CRASH) > 0F) {
                if (System.currentTimeMillis() - craft.getOrigPilotTime() <= 1000) {
                    continue;
                }
                Location loc = location.toBukkit(craft.getWorld());
                if (!loc.getBlock().getType().isAir() && ThreadLocalRandom.current().nextDouble(1) < .05) {
                    updates.add(new ExplosionUpdateCommand(loc,
                            craft.getCraftProperties().get(PropertyKeys.EXPLODE_ON_CRASH),
                            craft.getCraftProperties().get(PropertyKeys.INCENDIARY_ON_CRASH)));
                    collisionExplosion = true;
                }
            }
            MutableHitBox toRemove = new BitmapHitBox();
            MovecraftLocation next = location.translate(-dx, -dy, -dz);
            while (oldHitBox.contains(next)) {
                toRemove.add(next);
                next = next.translate(0, 1, 0);
            }
            craft.getCollapsedHitBox().addAll(toRemove);
            newHitBox.removeAll(toRemove);
        }
    }
}
