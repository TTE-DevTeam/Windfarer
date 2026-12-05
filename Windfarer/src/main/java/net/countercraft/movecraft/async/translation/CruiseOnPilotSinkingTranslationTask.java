package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.CruiseOnPilotCraft;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.util.Pair;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * Translation of a sunk cruise-on-pilot craft (e.g. a torpedo whose lifetime ended): It sinks like any other sinking
 * craft, but vanishes on impact instead of crumbling, so it never leaves blocks behind.
 */
public class CruiseOnPilotSinkingTranslationTask extends SinkingTranslationTask {

    public CruiseOnPilotSinkingTranslationTask(Craft c, World world, int dx, int dy, int dz, boolean followCraftWorld) {
        super(c, world, dx, dy, dz, followCraftWorld);
    }

    @Override
    protected void onCollisionsProcessed(@NotNull MutableHitBox collisionBox) {
        super.onCollisionsProcessed(collisionBox);
        if (collisionBox.isEmpty()) {
            return;
        }
        if (craft.getCraftProperties().get(PropertyKeys.FOCUSED_EXPLOSION)) {
            newHitBox = CruiseOnPilotTranslationTask.vanish(craft, oldHitBox, updates);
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

}
