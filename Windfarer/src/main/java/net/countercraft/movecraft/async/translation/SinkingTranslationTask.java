package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.Movecraft;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.CraftManager;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.events.CraftReleaseEvent;
import net.countercraft.movecraft.mapUpdater.update.BlockCreateCommand;
import net.countercraft.movecraft.mapUpdater.update.ExplosionUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.FallingBlockUpdateCommand;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Translation of a sinking craft: Falls through fall-through blocks, crumbles on collision and ignores
 * gravity, harvesting and the disabled state.
 */
public class SinkingTranslationTask extends TranslationTask {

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

    /**
     * The craft reached the bottom of the world: The lowest layer falls out of the world.
     */
    private void removeBottomLayer() {
        final World craftWorld = craft.getWorld();
        final int bottomY = oldHitBox.getMinY();
        final double chance = craft.getCraftProperties().get(PropertyKeys.FALL_OUT_OF_WORLD_BLOCK_CHANCE);

        final MutableHitBox remaining = new BitmapHitBox(oldHitBox);
        for (MovecraftLocation location : oldHitBox) {
            if (location.getY() != bottomY) {
                continue;
            }
            if (chance > 0.0D && ThreadLocalRandom.current().nextDouble() <= chance) {
                updates.add(new FallingBlockUpdateCommand(craftWorld, location));
            }
            updates.add(new BlockCreateCommand(craftWorld, location, Material.AIR));
            remaining.remove(location);
        }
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
