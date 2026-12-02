package net.countercraft.movecraft.mapUpdater.update;

import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.MovecraftRotation;
import net.countercraft.movecraft.TrackedLocation;
import net.countercraft.movecraft.craft.Craft;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Applies the new reference point of a craft and, for rotations, rotates its tracked locations (burners, signs, ...)
 * around it. Tracked locations are stored relative to the craft origin, so both have to change together, and only
 * together with the movement itself: if a movement is dropped, the craft keeps its origin and its tracked locations.
 */
public class CraftOriginUpdateCommand extends UpdateCommand {
    private final Craft craft;
    private final MovecraftLocation newOrigin;
    private final @Nullable MovecraftRotation rotation;

    public CraftOriginUpdateCommand(@NotNull Craft craft, @NotNull MovecraftLocation newOrigin, @Nullable MovecraftRotation rotation) {
        this.craft = craft;
        this.newOrigin = newOrigin;
        this.rotation = rotation;
    }

    @Override
    public void doUpdate() {
        craft.setDataTag(Craft.CRAFT_ORIGIN, newOrigin);
        if (rotation == null) {
            return;
        }
        // recursion through all subcrafts is not necessary as the trackedlocations are transferred to the subcraft
        for (Set<TrackedLocation> locations : craft.getTrackedLocations().values()) {
            for (TrackedLocation location : locations) {
                location.rotate(rotation);
            }
        }
    }
}
