package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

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
        if (collisionBox.isEmpty()) {
            return;
        }
        newHitBox = CruiseOnPilotTranslationTask.vanish(craft, oldHitBox, updates);
    }
}
