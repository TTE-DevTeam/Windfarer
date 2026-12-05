package net.countercraft.movecraft.mapUpdater.update;

import net.countercraft.movecraft.Movecraft;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import net.countercraft.movecraft.util.hitboxes.SynchronizedBitmapHitBox;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Removes blocks from a craft: They are replaced by air and are no longer part of the hitbox of the craft.
 * Used for blocks which are lost (disintegration, falling out of the world).
 * <p>
 * The locations are the ones the blocks had before the movement the command belongs to. If the craft moves, the
 * command has to run before the movement and has to know its displacement ({@link #setDisplacement}), as the hitbox
 * of the craft is already the one after the movement when the command runs.
 */
public class RemoveBlocksUpdateCommand extends UpdateCommand {
    private final @NotNull Craft craft;
    private final @NotNull World world;
    private final @NotNull List<MovecraftLocation> locations;
    private volatile @NotNull MovecraftLocation displacement = MovecraftLocation.zero();

    public RemoveBlocksUpdateCommand(@NotNull Craft craft, @NotNull Collection<MovecraftLocation> locations) {
        this.craft = craft;
        this.world = craft.getWorld();
        this.locations = new ArrayList<>(locations);
    }

    /**
     * @param displacement how far the craft moves in the movement this command belongs to, default: not at all
     */
    public void setDisplacement(@NotNull MovecraftLocation displacement) {
        this.displacement = displacement;
    }

    @Override
    public void doUpdate() {
        final BlockData air = Material.AIR.createBlockData();
        for (MovecraftLocation location : this.locations) {
            Movecraft.getInstance().getWorldHandler().setBlockFast(location.toBukkit(this.world), air);
        }
        // The hitbox of the craft already is the one after the movement
        final MovecraftLocation currentDisplacement = this.displacement;
        final List<MovecraftLocation> inHitBox = new ArrayList<>(this.locations.size());
        for (MovecraftLocation location : this.locations) {
            inHitBox.add(location.add(currentDisplacement));
        }
        final MutableHitBox remaining = new SynchronizedBitmapHitBox(this.craft.getHitBox());
        remaining.removeAll(inHitBox);
        this.craft.setHitBox(remaining);
    }
}
