package net.countercraft.movecraft.mapUpdater.update;

import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.CruiseOnPilotCraft;
import net.countercraft.movecraft.craft.CraftManager;
import net.countercraft.movecraft.events.CraftSinkEvent;
import net.countercraft.movecraft.events.CraftStopCruiseEvent;
import org.jetbrains.annotations.NotNull;

/**
 * Adds the distance of a movement to the distance the craft travelled so far and sinks the craft as soon as it
 * travelled its maximum distance. Runs after the movement itself (in the same batch of updates), so the sinking craft
 * is created from the shape the craft has after the movement.
 */
public class TravelDistanceUpdateCommand extends UpdateCommand {
    private final @NotNull Craft craft;
    private final double distance;
    private final int maxDistance;

    public TravelDistanceUpdateCommand(@NotNull Craft craft, double distance, int maxDistance) {
        this.craft = craft;
        this.distance = distance;
        this.maxDistance = maxDistance;
    }

    @Override
    public void doUpdate() {
        final double travelled = this.craft.getDataTag(CruiseOnPilotCraft.TRAVELLED_DISTANCE) + this.distance;
        this.craft.setDataTag(CruiseOnPilotCraft.TRAVELLED_DISTANCE, travelled);
        if (travelled < this.maxDistance || !CraftManager.getInstance().isStillAlive(this.craft)) {
            return;
        }
        this.craft.setCruising(false, CraftStopCruiseEvent.Reason.CRAFT_SUNK);
        CraftManager.getInstance().sink(this.craft, CraftSinkEvent.SIMPLE_SINK_REASONS.MAX_TRAVEL_DISTANCE);
    }
}
