package net.countercraft.movecraft.craft;

import net.countercraft.movecraft.async.translation.CruiseOnPilotTranslationTask;
import net.countercraft.movecraft.async.translation.TranslationTask;
import net.countercraft.movecraft.craft.datatag.CraftDataTagKey;
import net.countercraft.movecraft.craft.datatag.CraftDataTagRegistry;
import net.countercraft.movecraft.craft.type.TypeSafeCraftType;
import net.kyori.adventure.audience.Audience;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.NotNull;

public class CruiseOnPilotCraft extends PilotedCraftImpl {
    /** How far (in blocks) the craft travelled so far, see {@link net.countercraft.movecraft.craft.type.PropertyKeys#MAX_TRAVEL_DISTANCE} */
    public static final CraftDataTagKey<Double> TRAVELLED_DISTANCE = CraftDataTagRegistry.INSTANCE.registerTagKey(new NamespacedKey("windfarer", "travelled_distance"), craft -> 0.0D);

    public CruiseOnPilotCraft(@NotNull TypeSafeCraftType type, @NotNull World world, @NotNull Entity pilot) {
        super(type, world, pilot);
        this.setAudience(Audience.empty());
    }

    @Override
    @Deprecated(forRemoval = true)
    public @NotNull TranslationTask createTranslationTask(@NotNull World world, int dx, int dy, int dz, boolean followCraftWorld) {
        return new CruiseOnPilotTranslationTask(this, world, dx, dy, dz, followCraftWorld);
    }

    @Override
    public @NotNull Audience getAudience() {
        return Audience.empty();
    }

}
