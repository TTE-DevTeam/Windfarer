package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.CraftManager;
import net.countercraft.movecraft.craft.CruiseOnPilotCraft;
import net.countercraft.movecraft.events.CraftReleaseEvent;
import net.countercraft.movecraft.mapUpdater.update.BlockCreateCommand;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.mapUpdater.update.TravelDistanceUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.UpdateCommand;
import net.countercraft.movecraft.util.Pair;
import net.countercraft.movecraft.util.hitboxes.HitBox;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import net.countercraft.movecraft.util.hitboxes.SynchronizedBitmapHitBox;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.List;

/**
 * Translation of a cruise-on-pilot craft (e.g. projectiles): Releases and removes itself on collision.
 */
public class CruiseOnPilotTranslationTask extends TranslationTask {

    public CruiseOnPilotTranslationTask(Craft c, World world, int dx, int dy, int dz, boolean followCraftWorld) {
        super(c, world, dx, dy, dz, followCraftWorld);
    }

    @Override
    protected void onCollisionsProcessed(@NotNull MutableHitBox collisionBox) {
        super.onCollisionsProcessed(collisionBox);
        if (collisionBox.isEmpty()) {
            return;
        }
        if (craft.getCraftProperties().get(PropertyKeys.FOCUSED_EXPLOSION)) {
            newHitBox = vanish(craft, oldHitBox, updates);
        }
    }

    @Override
    protected boolean isCollisionExplosionReady() {
        if (!super.isCollisionExplosionReady()) {
            return false;
        }

        List<Pair<Integer, Integer>> windows = this.craft.getCraftProperties().get(PropertyKeys.EXPLOSION_ARMING_WINDOWS);
        if (windows.isEmpty()) {
            return true;
        }

        final double travelled = this.craft.getDataTag(CruiseOnPilotCraft.TRAVELLED_DISTANCE);
        for (Pair<Integer, Integer> window : windows) {
            if (window.getLeft() <= travelled && window.getRight() >= travelled) {
                return true;
            }
        }
        return false;
    }

    /**
     * Releases the craft and replaces all of its blocks by their phase blocks (what was there before), so it vanishes
     * without leaving anything behind. Shared by all kinds of cruise-on-pilot translations.
     *
     * @return the new hitbox of the craft, which is empty
     */
    static MutableHitBox vanish(@NotNull Craft craft, @NotNull HitBox oldHitBox, @NotNull Collection<UpdateCommand> updates) {
        CraftManager.getInstance().release(craft, CraftReleaseEvent.Reason.EMPTY, false);
        for (MovecraftLocation location : oldHitBox) {
            BlockData phaseBlock = craft.getPhaseBlocks().getOrDefault(location.toBukkit(craft.getWorld()),
                    Material.AIR.createBlockData());
            updates.add(new BlockCreateCommand(craft.getWorld(), location, phaseBlock));
        }
        return new SynchronizedBitmapHitBox();
    }

    @Override
    protected void onMovementCalculated() {
        final int maxTravelDistance = craft.getCraftProperties().get(PropertyKeys.MAX_TRAVEL_DISTANCE);
        if (maxTravelDistance <= 0 || newHitBox.isEmpty()) {
            // Unlimited, or the craft vanished on impact
            return;
        }
        // Applied after the movement: The craft sinks at the end of the movement which reached the limit
        updates.add(new TravelDistanceUpdateCommand(craft, Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz), maxTravelDistance));
    }

    @Override
    protected void onEntityMovementSkipped() {
        // Not necessary to release cruise-on-pilot crafts, they release themselves
    }
}
