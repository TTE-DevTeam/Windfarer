package net.countercraft.movecraft.async.translation;

import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.mapUpdater.update.BlockCreateCommand;
import net.countercraft.movecraft.mapUpdater.update.ExplosionUpdateCommand;
import net.countercraft.movecraft.mapUpdater.update.UpdateCommand;
import net.countercraft.movecraft.util.MathUtils;
import net.countercraft.movecraft.util.hitboxes.BitmapHitBox;
import net.countercraft.movecraft.util.hitboxes.MutableHitBox;
import net.countercraft.movecraft.util.hitboxes.SynchronizedBitmapHitBox;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Translation of a sinking craft using the "pretty sinking" process: The craft stays afloat for some time,
 * then disintegrates and explodes bit by bit. Only when it is damaged enough it starts to sink for real.
 */
public class PrettySinkingTranslationTask extends SinkingTranslationTask {
    private static final BlockFace[] CHECK_DIRECTIONS = new BlockFace[]{
            BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN};

    public PrettySinkingTranslationTask(Craft c, World world, int dx, int dy, int dz, boolean followCraftWorld) {
        super(c, world, dx, dy, dz, followCraftWorld);
    }

    @Override
    protected boolean beforeMovement() {
        if (!processPrettySinking()) {
            // Not sinking yet, only the disintegration (if any) takes place
            stayInPlace();
            return false;
        }
        return super.beforeMovement();
    }

    /**
     * @return true if the craft is damaged enough to actually sink now
     */
    private boolean processPrettySinking() {
        // We stay afloat for some time, then we play a sound every now and then
        // Then we will start to sink
        // If we fall under a certain minimal percentage of our original size, we will sink normally
        final int originalSize = craft.getOrigBlockCount();

        final long craftAge = System.currentTimeMillis() - craft.getOrigPilotTime();
        final long stayAfloatDuration = (long) craft.getOrigBlockCount() * (long) craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_TIME_BEFORE_DISINITEGRATION);
        if (stayAfloatDuration > 0 && craftAge <= stayAfloatDuration) {
            // Craft is still afloat => Does not begin to sink or disintegrate yet
            return false;
        }

        // craft config values
        final double maxRemainingPercentageBeforeSinking = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_SINK_MAX_REMAINING_PERCENTAGE);
        final double disintegrationChance = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_DISINTEGRATION_CHANCE);
        final double explosionChance = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_EXPLOSION_CHANCE);
        final int minDisintegrate = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_MIN_DISINTEGRATE_BLOCKS);
        final int maxDisintegrate = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_MAX_DISINTEGRATE_BLOCKS);
        final int minExplosions = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_MIN_EXPLOSIONS);
        final int maxExplosions = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_MAX_EXPLOSIONS);

        final ThreadLocalRandom random = ThreadLocalRandom.current();
        final World craftWorld = craft.getWorld();

        // Only blocks which are exposed to air can explode or disintegrate
        final List<MovecraftLocation> blocks = new ArrayList<>(oldHitBox.asSet());
        blocks.removeIf(movecraftLocation -> {
            Block block = movecraftLocation.toBukkit(craftWorld).getBlock();
            if (block.isEmpty()) {
                return true;
            }
            for (BlockFace face : CHECK_DIRECTIONS) {
                if (block.getRelative(face).isEmpty()) {
                    return false;
                }
            }
            return true;
        });

        Collections.shuffle(blocks, random);

        final MutableHitBox toRemove = new BitmapHitBox();
        // Also cause a explosion every now and then
        if (random.nextDouble() <= explosionChance) {
            int explosions = MathUtils.randomBetween(random, minExplosions, maxExplosions);
            for (int i = 0; i < explosions && !blocks.isEmpty(); i++) {
                MovecraftLocation movecraftLocation = blocks.removeFirst();
                Location bukkitLocation = movecraftLocation.toBukkit(craftWorld);
                if (bukkitLocation.getBlock().isEmpty()) {
                    continue;
                }
                updates.add(new ExplosionUpdateCommand(bukkitLocation, 4.0F, false));
            }
        }
        if (random.nextDouble() <= disintegrationChance) {
            int disintegrations = MathUtils.randomBetween(random, minDisintegrate, maxDisintegrate);
            // First: Play sound
            // TODO: Change to configured sound instead
            final String disintegrationSound = craft.getCraftProperties().get(PropertyKeys.ALTERNATIVE_SINKING_DISINTEGRATION_SOUND);
            if (!(disintegrationSound == null || disintegrationSound.isBlank())) {
                final int radius = (int) (Math.max(Math.max(oldHitBox.getXLength(), oldHitBox.getYLength()), oldHitBox.getZLength()) * 1.5D);
                final Location centerLocation = craft.getCraftOrigin().toBukkit(craftWorld);
                updates.add(new UpdateCommand() {
                    @Override
                    public void doUpdate() {
                        for (Player player : centerLocation.getWorld().getNearbyPlayers(centerLocation, radius)) {
                            player.playSound(centerLocation, disintegrationSound, 2.0F, 1.0F);
                        }
                    }
                });
            }
            // Second: disintegrate the ship
            for (int i = 0; i < disintegrations && !blocks.isEmpty(); i++) {
                MovecraftLocation movecraftLocation = blocks.removeFirst();
                toRemove.add(movecraftLocation);
                updates.add(new BlockCreateCommand(movecraftLocation, Material.AIR.createBlockData(), craft));
            }
        }

        if (!toRemove.isEmpty()) {
            final MutableHitBox remaining = new BitmapHitBox(oldHitBox);
            remaining.removeAll(toRemove);
            oldHitBox = new SynchronizedBitmapHitBox(remaining);
        }

        int nonNegligibleBlocks = craft.getDataTag(Craft.NON_NEGLIGIBLE_BLOCKS);
        int nonNegligibleSolidBlocks = craft.getDataTag(Craft.NON_NEGLIGIBLE_SOLID_BLOCKS);
        final int currentSize = (craft.getCraftProperties().get(PropertyKeys.BLOCKED_BY_WATER) ? nonNegligibleBlocks : nonNegligibleSolidBlocks);
        final double remainingSizePercentage = ((double) currentSize) / ((double) originalSize);

        // We are still not damaged enough to actually sink, so postpone the uninevitable
        return maxRemainingPercentageBeforeSinking > remainingSizePercentage;
    }
}
