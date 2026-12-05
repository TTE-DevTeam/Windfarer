package net.countercraft.movecraft.craft;

import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.MovecraftRotation;
import net.countercraft.movecraft.async.rotation.RotationTask;
import net.countercraft.movecraft.async.rotation.SinkingRotationTask;
import net.countercraft.movecraft.async.translation.CruiseOnPilotSinkingTranslationTask;
import net.countercraft.movecraft.async.translation.PrettySinkingTranslationTask;
import net.countercraft.movecraft.async.translation.SinkingTranslationTask;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.async.translation.TranslationTask;
import net.countercraft.movecraft.features.contacts.ContactProvider;
import net.countercraft.movecraft.processing.MovecraftWorld;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

import java.util.function.BiConsumer;

public class SinkingCraftImpl extends BaseCraft implements SinkingCraft, ContactProvider {
    public SinkingCraftImpl(@NotNull Craft original) {
        super(original.getCraftProperties(), original.getWorld(), original.getUUID());
        hitBox = original.getHitBox();
        collapsedHitBox.addAll(original.getCollapsedHitBox());
        fluidLocations = original.getFluidLocations();
        setOrigBlockCount(original.getOrigBlockCount());
        setCruiseDirection(original.getCruiseDirection());
        setLastTranslation(original.getLastTranslation());
        // If the craft is sinking we dont need an audience anymore
        setAudience(Audience.empty());
    }

    @Override
    @Deprecated(forRemoval = true)
    public @NotNull TranslationTask createTranslationTask(@NotNull World world, int dx, int dy, int dz, boolean followCraftWorld) {
        if (getCraftProperties().get(PropertyKeys.CRUISE_ON_PILOT)) {
            // Crafts like torpedoes vanish on impact, they must not crumble and leave their blocks behind
            return new CruiseOnPilotSinkingTranslationTask(this, world, dx, dy, dz, followCraftWorld);
        }
        if (getCraftProperties().get(PropertyKeys.USE_ALTERNATIVE_SINKING_PROCESS)) {
            return new PrettySinkingTranslationTask(this, world, dx, dy, dz, followCraftWorld);
        }
        return new SinkingTranslationTask(this, world, dx, dy, dz, followCraftWorld);
    }

    @Override
    @Deprecated(forRemoval = true)
    public @NotNull RotationTask createRotationTask(@NotNull MovecraftRotation rotation, @NotNull MovecraftLocation originPoint, boolean isSubCraft, BiConsumer<Craft, MovecraftRotation> rotationProcessor) {
        return new SinkingRotationTask(this, originPoint, rotation, getWorld(), isSubCraft, rotationProcessor);
    }

    @Override
    public @NotNull Audience getAudience() {
        return Audience.empty();
    }

    @Override
    public Component getDetectedMessage(boolean isNew, Craft detectingCraft) {
        return Component.empty();
    }

    @Override
    public boolean contactPickedUpBy(Craft other) {
        return false;
    }

    @Override
    public MovecraftLocation getContactLocation() {
        return this.getCraftOrigin();
    }

    @Override
    public double getDetectionMultiplier(boolean overWaterLine, MovecraftWorld world) {
        return 0;
    }
}
