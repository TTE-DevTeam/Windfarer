package net.countercraft.movecraft.mapUpdater.update;

import net.countercraft.movecraft.MovecraftLocation;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.FallingBlock;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Turns the block at the given location into a falling block that is thrown in a random direction.
 * The block itself is not removed, use a {@link BlockCreateCommand} after this command for that.
 */
public class FallingBlockUpdateCommand extends UpdateCommand {
    private final World world;
    private final MovecraftLocation location;

    public FallingBlockUpdateCommand(@NotNull World world, @NotNull MovecraftLocation location) {
        this.world = world;
        this.location = location;
    }

    @Override
    public void doUpdate() {
        final Location bukkitLocation = location.toBukkit(world);
        final ThreadLocalRandom random = ThreadLocalRandom.current();
        final FallingBlock fallingBlock = world.spawnFallingBlock(bukkitLocation, bukkitLocation.getBlock().getBlockData());
        fallingBlock.setDropItem(false);
        final Vector velocity = new Vector(random.nextDouble() - 0.5D, fallingBlock.getVelocity().getY() / 2.0D, random.nextDouble() - 0.5D);
        fallingBlock.setVelocity(velocity.normalize().multiply(0.5D));
    }
}
