package net.countercraft.movecraft.async.rotation;

import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.MovecraftRotation;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.NotNull;

import java.util.function.BiConsumer;

/**
 * Rotation of a sinking craft: Works while disabled and only moves entities if the craft type allows more than players.
 */
public class SinkingRotationTask extends RotationTask {

    public SinkingRotationTask(Craft c, MovecraftLocation originPoint, MovecraftRotation rotation, World w, boolean isSubCraft, BiConsumer<Craft, MovecraftRotation> rotationProcessor) {
        super(c, originPoint, rotation, w, isSubCraft, rotationProcessor);
    }

    @Override
    protected boolean requiresFuel() {
        return false;
    }

    @Override
    protected boolean canRotateWhileDisabled() {
        return true;
    }

    @Override
    protected boolean shouldRotateEntities() {
        return super.shouldRotateEntities() && !craft.getCraftProperties().get(PropertyKeys.ONLY_MOVE_PLAYERS);
    }

    @Override
    protected boolean isEntityExcluded(@NotNull Entity entity) {
        return craft.getCraftProperties().get(PropertyKeys.ONLY_MOVE_PLAYERS);
    }
}
