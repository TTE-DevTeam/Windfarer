package net.countercraft.movecraft.processing.tasks.detection;

import com.google.common.base.Functions;
import com.google.common.collect.Lists;
import net.countercraft.movecraft.Movecraft;
import net.countercraft.movecraft.MovecraftLocation;
import net.countercraft.movecraft.async.AbstractWorker;
import net.countercraft.movecraft.craft.Craft;
import net.countercraft.movecraft.craft.CraftManager;
import net.countercraft.movecraft.craft.SubCraft;
import net.countercraft.movecraft.craft.type.PropertyKeys;
import net.countercraft.movecraft.craft.type.TypeSafeCraftType;
import net.countercraft.movecraft.craft.type.property.BlockSetProperty;
import net.countercraft.movecraft.events.CraftDetectEvent;
import net.countercraft.movecraft.events.CraftGatherAdditionalDetectionStepsEvent;
import net.countercraft.movecraft.events.CraftPilotEvent;
import net.countercraft.movecraft.features.status.StatusUpdateTask;
import net.countercraft.movecraft.localisation.I18nSupport;
import net.countercraft.movecraft.processing.MovecraftWorld;
import net.countercraft.movecraft.processing.WorldManager;
import net.countercraft.movecraft.processing.effects.Effect;
import net.countercraft.movecraft.processing.functions.CraftSupplier;
import net.countercraft.movecraft.processing.functions.DetectionPredicate;
import net.countercraft.movecraft.processing.functions.Result;
import net.countercraft.movecraft.processing.tasks.detection.validators.AllowedBlockValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.DetectionBlockValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.FlyBlockValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.ForbiddenBlockValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.ForbiddenSignStringValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.NameSignValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.PilotSignValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.SizeValidator;
import net.countercraft.movecraft.processing.tasks.detection.validators.WaterContactValidator;
import net.countercraft.movecraft.processing.worker.WorldManagerWorker;
import net.countercraft.movecraft.sign.AbstractMovecraftSign;
import net.countercraft.movecraft.sign.CraftSignManager;
import net.countercraft.movecraft.sign.MovecraftSignRegistry;
import net.countercraft.movecraft.sign.SignListener;
import net.countercraft.movecraft.util.*;
import net.countercraft.movecraft.util.hitboxes.*;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class DetectionTask implements Supplier<Effect> {

    private static final AllowedBlockValidator ALLOWED_BLOCK_VALIDATOR = new AllowedBlockValidator();
    private static final ForbiddenBlockValidator FORBIDDEN_BLOCK_VALIDATOR = new ForbiddenBlockValidator();
    private static final List<DetectionPredicate<MovecraftLocation>> VALIDATORS = List.of(
            new ForbiddenSignStringValidator(),
            new NameSignValidator(),
            new PilotSignValidator()
    );
    private static final List<DetectionPredicate<Map<NamespacedKey, Deque<MovecraftLocation>>>> COMPLETION_VALIDATORS = List.of(
            new SizeValidator(),
            new FlyBlockValidator(),
            new DetectionBlockValidator()
    );
    private static final List<DetectionPredicate<Map<NamespacedKey, Deque<MovecraftLocation>>>> VISITED_VALIDATORS = List.of(
            new WaterContactValidator()
    );

    private static final List<BiFunction<Supplier<Effect>, Craft, Supplier<Effect>>> additionalStepsBuilder = createAdditionalStepConstructors();

    private static List<BiFunction<Supplier<Effect>, Craft, Supplier<Effect>>> createAdditionalStepConstructors() {
        ArrayList<BiFunction<Supplier<Effect>, Craft, Supplier<Effect>>> additionalSteps = new ArrayList<>();
        Bukkit.getPluginManager().callEvent(new CraftGatherAdditionalDetectionStepsEvent(additionalSteps));
        return additionalSteps;
    }


    private final MovecraftLocation startLocation;
    private final MovecraftWorld movecraftWorld;
    private final TypeSafeCraftType type;
    private final CraftSupplier supplier;
    private final World world;
    private final Entity pilot;
    private final Audience audience;
    private final Function<Craft, Effect> postDetection;
    private final Function<@Nullable Craft, Effect> alwaysRunAfter;
    private volatile Runnable failureCallback;
    private final java.util.concurrent.atomic.AtomicBoolean failureReported = new java.util.concurrent.atomic.AtomicBoolean();

    private final LongAdder size = new LongAdder();
    private final Set<MovecraftLocation> visited = new AtomicLocationSet();
    private final ConcurrentMap<NamespacedKey, Deque<MovecraftLocation>> materials = new ConcurrentHashMap<>();
    private final ConcurrentMap<NamespacedKey, Deque<MovecraftLocation>> visitedMaterials = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<MovecraftLocation> fluid = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<MovecraftLocation> illegal = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<MovecraftLocation> legal = new ConcurrentLinkedDeque<>();


    public DetectionTask(@NotNull MovecraftLocation startLocation, @NotNull MovecraftWorld movecraftWorld,
                         @NotNull TypeSafeCraftType type, @NotNull CraftSupplier supplier,
                         @NotNull World world, @Nullable Entity pilot,
                         @NotNull Audience audience,
                         @NotNull Function<Craft, Effect> postDetection) {
        this(startLocation, movecraftWorld, type, supplier, world, pilot, audience, postDetection, null);
    }

    public DetectionTask(@NotNull MovecraftLocation startLocation, @NotNull MovecraftWorld movecraftWorld,
                            @NotNull TypeSafeCraftType type, @NotNull CraftSupplier supplier,
                            @NotNull World world, @Nullable Entity pilot,
                            @NotNull Audience audience,
                            @NotNull Function<Craft, Effect> postDetection,
                            @Nullable Function<@Nullable Craft, Effect> alwaysRunAFter) {
        this.startLocation = startLocation;
        this.movecraftWorld = movecraftWorld;
        this.type = type;
        this.supplier = supplier;

        this.world = world;
        this.pilot = pilot;
        this.audience = audience;
        this.postDetection = postDetection;
        this.alwaysRunAfter = alwaysRunAFter;
    }

    @Deprecated
    @NotNull
    private Effect water(@NotNull Craft craft) {
        final int waterLine = WorldManager.INSTANCE.executeMain(craft::getWaterLine);
        if (craft.getCraftProperties().get(PropertyKeys.BLOCKED_BY_WATER) || craft.getHitBox().getMinY() > waterLine)
            return () -> {};

        var badWorld = WorldManager.INSTANCE.executeMain(craft::getWorld);
        //The subtraction of the set of coordinates in the HitBox cube and the HitBox itself
        final HitBox invertedHitBox = new BitmapHitBox(craft.getHitBox().boundingHitBox()).difference(craft.getHitBox());

        //A set of locations that are confirmed to be "exterior" locations
        final MutableHitBox confirmed = new BitmapHitBox();
        final MutableHitBox entireHitbox = new BitmapHitBox(craft.getHitBox());

        //place phased blocks
        final Set<Location> overlap = new HashSet<>(craft.getPhaseBlocks().keySet());
        overlap.retainAll(craft.getHitBox().asSet().stream().map(l -> l.toBukkit(badWorld)).collect(Collectors.toSet()));
        final int minX = craft.getHitBox().getMinX();
        final int maxX = craft.getHitBox().getMaxX();
        final int minY = craft.getHitBox().getMinY();
        final int maxY = overlap.isEmpty() ? craft.getHitBox().getMaxY() : Collections.max(overlap, Comparator.comparingInt(Location::getBlockY)).getBlockY();
        final int minZ = craft.getHitBox().getMinZ();
        final int maxZ = craft.getHitBox().getMaxZ();
        final HitBox[] surfaces = {
                new SolidHitBox(new MovecraftLocation(minX, minY, minZ), new MovecraftLocation(minX, maxY, maxZ)),
                new SolidHitBox(new MovecraftLocation(minX, minY, minZ), new MovecraftLocation(maxX, maxY, minZ)),
                new SolidHitBox(new MovecraftLocation(maxX, minY, maxZ), new MovecraftLocation(minX, maxY, maxZ)),
                new SolidHitBox(new MovecraftLocation(maxX, minY, maxZ), new MovecraftLocation(maxX, maxY, minZ)),
                new SolidHitBox(new MovecraftLocation(minX, minY, minZ), new MovecraftLocation(maxX, minY, maxZ))
        };
        final MutableHitBox validExterior = new BitmapHitBox();
        for (HitBox hitBox : surfaces) {
            validExterior.addAll(new BitmapHitBox(hitBox).difference(craft.getHitBox()));
        }

        //Check to see which locations in the from set are actually outside of the craft
        //use a modified BFS for multiple origin elements
        SetHitBox visited = new SetHitBox();
        Queue<MovecraftLocation> queue = Lists.newLinkedList(validExterior);
        while (!queue.isEmpty()) {
            MovecraftLocation node = queue.poll();
            if (visited.contains(node))
                continue;
            visited.add(node);
            //If the node is already a valid member of the exterior of the HitBox, continued search is unitary.
            for (MovecraftLocation neighbor : CollectionUtils.neighbors(invertedHitBox, node)) {
                queue.add(neighbor);
            }
        }
        confirmed.addAll(visited);
        entireHitbox.addAll(invertedHitBox.difference(confirmed));

        var waterData = Bukkit.createBlockData(Material.WATER);
        return () -> {
            for (MovecraftLocation location : entireHitbox) {
                if (location.getY() <= waterLine) {
                    craft.getPhaseBlocks().put(location.toBukkit(badWorld), waterData);
                }
            }
        };

    }

    @NotNull
    private Set<Craft> findParents(@NotNull HitBox hitBox) {
        SolidHitBox solidHitBox = hitBox.boundingHitBox();
        Set<Craft> nearby = new HashSet<>();
        for(Craft c : CraftManager.getInstance()) {
            // Add the craft to nearby if their bounding boxes intersect
            SolidHitBox otherSolidBox = c.getHitBox().boundingHitBox();
            if(solidHitBox.intersects(otherSolidBox))
                nearby.add(c);
        }

        Set<Craft> parents = new HashSet<>();
        for(var loc : hitBox) {
            if(nearby.size() == 0)
                break;

            for(Craft c : nearby) {
                if(c.getHitBox().contains(loc)) {
                    parents.add(c);
                }
            }
            // Clear out crafts from nearby as they get added to parents
            nearby.removeAll(parents);
        }
        return parents;
    }

    /**
     * Sets a callback which is run (once, on the thread of the task) whenever the detection fails, no matter why:
     * failed validation, the supplier rejecting the craft, a cancelled detect event or an exception.
     * It is never run if the detection succeeds.
     */
    public DetectionTask withFailureCallback(@Nullable Runnable callback) {
        this.failureCallback = callback;
        return this;
    }

    private void notifyFailure() {
        final Runnable callback = this.failureCallback;
        if (callback != null && this.failureReported.compareAndSet(false, true)) {
            try {
                callback.run();
            } catch (RuntimeException exception) {
                Movecraft.getInstance().getLogger().log(java.util.logging.Level.SEVERE, "Detection failure callback failed", exception);
            }
        }
    }

    @Override
    public Effect get() {
        try {
            return this.detect();
        } catch (RuntimeException | Error throwable) {
            this.notifyFailure();
            throw throwable;
        }
    }

    private Effect detect() {
        final long startTime = System.currentTimeMillis();
        this.audience.sendMessage(Component.text("Starting detection... Please wait..."));
        Movecraft.getInstance().getLogger().info(String.format("Starting detection task for pilot <%s> and type <%s>...", pilot == null ? "NULL" : pilot.getUniqueId(), this.type.getName()));
        frontier();
        if (!illegal.isEmpty()) {
            this.notifyFailure();
            if (this.alwaysRunAfter != null) {
                this.alwaysRunAfter.apply(null);
            }
            Movecraft.getInstance().getLogger().info(String.format("Detection task for pilot <%s> FAILED during validation! Illegal size: %d", pilot == null ? "NULL" : pilot.getUniqueId(), illegal.size()));
            return null;
        }
        // Safeguard, someone somehow managed to detect a craft of size 0...
        if (legal.isEmpty()) {
            this.notifyFailure();
            if (this.alwaysRunAfter != null) {
                this.alwaysRunAfter.apply(null);
            }
            Movecraft.getInstance().getLogger().info(String.format("Detection task for pilot <%s> FAILED during validation! Illegal size: %d", pilot == null ? "NULL" : pilot.getUniqueId(), legal.size()));
            return null;
        }

        var result = COMPLETION_VALIDATORS.stream().reduce(DetectionPredicate::and).orElse(
                (a, b, c, d) -> Result.fail()
        ).validate(materials, type, movecraftWorld, pilot);
        result = result.isSucess() ? VISITED_VALIDATORS.stream().reduce(DetectionPredicate::and).orElse(
                (a, b, c, d) -> Result.fail()
        ).validate(visitedMaterials, type, movecraftWorld, pilot) : result;
        if (!result.isSucess()) {
            this.notifyFailure();
            Component message = result.getMessageComponent();
            if (this.alwaysRunAfter != null)
                this.alwaysRunAfter.apply(null);
            Movecraft.getInstance().getLogger().info(String.format("Detection task for pilot <%s> FAILED during validation! Message: <%s>", pilot == null ? "NULL" : pilot.getUniqueId(), result.getMessage()));
            return () -> audience.sendMessage(message);
        }

        var hitbox = new SynchronizedBitmapHitBox(legal);
        var parents = findParents(hitbox);

        var supplied = supplier.apply(type, world, pilot, parents);
        result = supplied.getLeft();
        Craft craft = supplied.getRight();

        if (type.get(PropertyKeys.MUST_BE_SUBCRAFT) && !(craft instanceof SubCraft)) {
            result = Result.failWithMessage(I18nSupport.getInternationalisedString("Detection - Must Be Subcraft"));
        }

        // A subcraft may only use blocks of its parent, it must not take blocks of other crafts or of the world
        if (result.isSucess() && craft instanceof SubCraft subCraft && subCraft.getParent() != null
                && !hitbox.difference(subCraft.getParent().getHitBox()).isEmpty()) {
            result = Result.failWithMessage(I18nSupport.getInternationalisedString("Detection - Failed - Subcraft outside of parent"));
        }

        if (!result.isSucess()) {
            this.notifyFailure();
            Component message = result.getMessageComponent();
            if (this.alwaysRunAfter != null)
                this.alwaysRunAfter.apply(craft);
            Movecraft.getInstance().getLogger().info(String.format("Detection task for pilot <%s> FAILED during validation! Message: <%s>", pilot == null ? "NULL" : pilot.getUniqueId(), result.getMessage()));
            return () -> audience.sendMessage(message);
        }

        craft.setAudience(audience);
        craft.setHitBox(hitbox);
        craft.setFluidLocations(new SynchronizedBitmapHitBox(fluid));
        craft.setOrigBlockCount(craft.getHitBox().size());

        detectSigns(craft);

        calculateAndSetStatusValues(craft);

        Set<Effect> additionalEffects = new HashSet<>();
        runAdditionalSteps(craft, additionalEffects);

        final CraftDetectEvent event = new CraftDetectEvent(craft, startLocation);

        WorldManager.INSTANCE.executeMain(() -> Bukkit.getPluginManager().callEvent(event));
        if (event.isCancelled()) {
            this.notifyFailure();
            Movecraft.getInstance().getLogger().info(String.format("Detection task for pilot <%s> FAILED! DetectEvent was cancelled. Message: <%s>", pilot == null ? "NULL" : pilot.getUniqueId(), event.getFailMessage()));
            return () -> craft.getAudience().sendMessage(Component.text(event.getFailMessage()));
        }

        Movecraft.getInstance().getLogger().info(String.format("Finished detection task for pilot <%s>! Time taken: %dms", pilot == null ? "NULL" : pilot.getUniqueId(), System.currentTimeMillis() - startTime));
        CraftManager.getInstance().addCraftInPostDetection(craft);
        return ((Effect) () -> {
            // Notify player and console
            craft.getAudience().sendMessage(Component.text(String.format(
                    "%s Size: %s",
                    I18nSupport.getInternationalisedString("Detection - Successfully piloted craft"),
                    craft.getHitBox().size()
            )));
            Movecraft.getInstance().getLogger().info(String.format(
                    I18nSupport.getInternationalisedString("Detection - Success - Log Output"),
                    pilot == null ? "null" : pilot.getName(),
                    craft.getCraftProperties().getName(),
                    craft.getHitBox().size(),
                    craft.getHitBox().getMinX(),
                    craft.getHitBox().getMinY(),
                    craft.getHitBox().getMinZ(),
                    craft.getWorld().getName()
            ));
        }).andThen(
                // Apply water effect
                water(craft) //TODO: Remove
        )
        .andThen(buildAdditionalStepEffects(additionalEffects, craft))
        .andThen(
                // Fire off pilot event
                () -> Bukkit.getServer().getPluginManager().callEvent(
                        new CraftPilotEvent(craft, CraftPilotEvent.Reason.PLAYER))
        ).andThen(
                () -> {
                    if (this.alwaysRunAfter != null) {
                        try {
                            this.alwaysRunAfter.apply(craft);
                        } catch(Exception exception) {
                            exception.printStackTrace();
                        }
                    }
                }
        ).andThen(
                // Apply post detection effect
                postDetection.apply(craft)
        ).andThen(
                // Add craft to CraftManager, unless it was released by the post detection effect already
                () -> {
                    if (CraftManager.getInstance().isInPostDetection(craft)) {
                        CraftManager.getInstance().add(craft);
                    }
                }
        );
    }

    private void calculateAndSetStatusValues(Craft craft) {
        // Compute datatags for status and throw StatusEvent as Effect
        final Counter<NamespacedKey> counter = new Counter<>();
        final HitBox hitBox = craft.getHitBox();
        // TODO: Is this fast enough?
        this.materials.entrySet().forEach((entry) -> {
            int count = 0;
            for (MovecraftLocation locTmp : entry.getValue()) {
                if (hitBox.contains(locTmp)) {
                    count++;
                }
            }
            if (count > 0) {
                counter.add(entry.getKey(), count);
            }
        });
        final int fireBlocks = counter.get(Material.FIRE.getKey());
        final int nonNegligable = hitBox.size() - fireBlocks;
        final int nonNegligableSolid = nonNegligable - this.fluid.size();

        StatusUpdateTask.fillMoveBlockAndFlyBlockDatatags(counter, nonNegligable, nonNegligableSolid, craft);
    }

    protected void runAdditionalSteps(final Craft craft, Set<Effect> additionalEffects) {
        Movecraft.getInstance().getLogger().info(String.format("Starting %d additional detection steps...", additionalStepsBuilder.size()));
        final long startTime = System.currentTimeMillis();
        // TODO: Perhaps run these async?
        for (BiFunction<Supplier<Effect>, Craft, Supplier<Effect>> entry : additionalStepsBuilder) {
            final Supplier<Effect> task = entry.apply(this, craft);
            if (task != null) {
                try {
                    final Effect effect = task.get();
                    if (effect != null) {
                        additionalEffects.add(effect);
                    }
                } catch(Exception exception) {
                    Movecraft.getInstance().getLogger().warning("Caught exception during execution of additional detection step of type: <" + task.getClass() + ">!");
                    exception.printStackTrace();
                }
            }
        }
        Movecraft.getInstance().getLogger().info(String.format("Finished %d additional detection steps! Time taken: %dms", additionalStepsBuilder.size(), System.currentTimeMillis() - startTime));
    }

    /*
     * Detects all signs in the hitboxes and registers them to the SignManager
     */
    protected void detectSigns(final Craft craft) {
        final CraftSignManager signManager = CraftSignManager.of(craft, false);
        Movecraft.getInstance().getLogger().info("Starting detection of signs aboard craft...");
        final long startTime = System.currentTimeMillis();
        Set<MovecraftLocation> signs = BlockCollectionUtil.getLocations(
                craft,
                (loc, world, craftTmp) -> {
                    final Material type = world.getMaterial(loc);
                    if (!Tag.ALL_SIGNS.isTagged(type))
                        return Result.fail();

                    final BlockState blockState = world.getState(loc);
                    if (blockState instanceof Sign) {
                        return Result.succeed();
                    } else {
                        return Result.fail();
                    }
                },
                (loc, world, craftTmp) -> {
                    final BlockState blockState = world.getState(loc);
                    if (blockState instanceof Sign sign) {
                        for (SignListener.SignWrapper wrapper : SignListener.INSTANCE.getSignWrappers(sign)) {
                            AbstractMovecraftSign acs = MovecraftSignRegistry.INSTANCE.get(wrapper.getRaw(0));
                            if (acs != null) {
                                signManager.addSign(acs.getClass(), loc);
                            }
                        }
                    }
                }
        );
        Movecraft.getInstance().getLogger().info(String.format("Detected %d signs aboard craft! Time taken: %dms", signs.size(), System.currentTimeMillis() - startTime));
    }

    private void frontier() {
        ConcurrentLinkedQueue<MovecraftLocation> currentFrontier = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<MovecraftLocation> nextFrontier = new ConcurrentLinkedQueue<>();
        currentFrontier.add(startLocation);
        currentFrontier.addAll(type.get(PropertyKeys.DETECTION_DIRECTIONS).stream().map(startLocation::add).collect(Collectors.toList()));

        WorldManagerWorker worker = WorldManager.INSTANCE.getCurrentWorker();
        if (worker == null) {
            throw new IllegalStateException("No WorldManagerWorker for current thread!");
        }
//        final int threads = Runtime.getRuntime().availableProcessors();
        final int threads = worker.getThreadCount();
        while(!currentFrontier.isEmpty() && size.intValue() < type.get(PropertyKeys.MAX_SIZE) + threads) {
//            List<ForkJoinTask<?>> tasks = new ArrayList<>();
//            for(int j = 0; j < threads ; j++) {
//                tasks.add(ForkJoinPool.commonPool().submit(new DetectAction(worker, currentFrontier, nextFrontier)));
//            }
            List<CompletableFuture<Void>> tasks = new ArrayList<>();
            for(int j = 0; j < threads ; j++) {
                tasks.add(
                        worker.submit(
                                new DetectAction(worker, currentFrontier, nextFrontier)
                        )
                );
            }

            for(var task : tasks) {
                task.join();
            }
            currentFrontier = nextFrontier;
            nextFrontier = new ConcurrentLinkedQueue<>();
        }
    }

    @Override
    public String toString(){
        return String.format("DetectionTask{%s:%s:%s}", pilot, type, startLocation);
    }

    private class DetectAction extends AbstractWorker<Void> {
        private final ConcurrentLinkedQueue<MovecraftLocation> currentFrontier;
        private final ConcurrentLinkedQueue<MovecraftLocation> nextFrontier;
        private static DetectionPredicate<MovecraftLocation> chain;

        static {
            chain = FORBIDDEN_BLOCK_VALIDATOR;
            for(var validator : VALIDATORS) {
                chain = chain.and(validator);
            }
        }

        private DetectAction(final WorldManagerWorker worker, ConcurrentLinkedQueue<MovecraftLocation> currentFrontier, ConcurrentLinkedQueue<MovecraftLocation> nextFrontier) {
            super(worker);
            this.currentFrontier = currentFrontier;
            this.nextFrontier = nextFrontier;
        }

        @Override
        public Void callInternally() {
            MovecraftLocation probe;
            BlockSetProperty directionalDependent = type.get(PropertyKeys.DIRECTIONAL_DEPENDENT_MATERIALS);

            while((probe = currentFrontier.poll()) != null) {
                BlockData blockData = movecraftWorld.getData(probe);
                NamespacedKey material = NamespacedIDUtil.getBlockID(blockData);

                if (directionalDependent.contains(material)) {
                    BlockFace supportFace = SupportUtils.getSupportFace(blockData);
                    if (supportFace != null) {
                        MovecraftLocation relativeLoc = probe.getRelative(supportFace);

                        if (!legal.contains(relativeLoc))
                            continue;
                    }
                }

                if(!visited.add(probe))
                    continue;

                visitedMaterials.computeIfAbsent(material, Functions.forSupplier(ConcurrentLinkedDeque::new)).add(probe);
                // TODO: Use BlockData.getAsString() for validation
                if(!ALLOWED_BLOCK_VALIDATOR.validate(probe, type, movecraftWorld, pilot).isSucess())
                    continue;

                var result = chain.validate(probe, type, movecraftWorld, pilot);

                if (result.isSucess()) {
                    legal.add(probe);
                    if (Tags.FLUID.contains(material))
                        fluid.add(probe);

                    size.increment();
                    materials.computeIfAbsent(material, Functions.forSupplier(ConcurrentLinkedDeque::new)).add(probe);
                    for (MovecraftLocation shift : type.get(PropertyKeys.DETECTION_DIRECTIONS)) {
                        var shifted = probe.add(shift);
                        nextFrontier.add(shifted);
                    }
                } else {
                    illegal.add(probe);
                    audience.sendMessage(result.getMessageComponent());
                }
            }
            return null;
        }
    }

    protected Effect buildAdditionalStepEffects(final Set<Effect> effects, final Craft craft) {
        Effect result;
        final Effect startStepsMessage = ((Effect) () -> {
            Movecraft.getInstance().getLogger().info(String.format(
                    "Starting %d additional Effects from additional detection steps for craft <%s>",
                    effects.size(),
                    craft.getUUID().toString()
            ));
        });
        result = startStepsMessage;

        // DONE: Add API to add additional tasks or effects to run during detection
        for (Effect effect : effects) {
            result = result.andThen(effect);
        }

        final Effect endStepsMessage = ((Effect) () -> {
            Movecraft.getInstance().getLogger().info(String.format(
                    "Finished %d additional Effects from additional detection for craft <%s>",
                    effects.size(),
                    craft.getUUID().toString()
            ));
        });
        result = result.andThen(endStepsMessage);

        return result;
    }

}
