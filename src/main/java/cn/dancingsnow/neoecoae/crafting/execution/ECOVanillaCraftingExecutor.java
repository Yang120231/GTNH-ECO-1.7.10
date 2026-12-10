package cn.dancingsnow.neoecoae.crafting.execution;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;

import appeng.api.AEApi;
import appeng.api.config.Actionable;
import appeng.api.config.FuzzyMode;
import appeng.api.config.PowerMultiplier;
import appeng.api.config.Upgrades;
import appeng.api.networking.crafting.ICraftingMedium;
import appeng.api.networking.crafting.ICraftingMedium.BlockingMode;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.energy.IEnergyGrid;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IItemList;
import appeng.container.ContainerNull;
import appeng.helpers.DualityInterface;
import appeng.me.cache.CraftingGridCache;
import appeng.util.Platform;
import appeng.util.inv.MEInventoryCrafting;
import appeng.util.item.AEItemStack;
import cn.dancingsnow.neoecoae.api.me.provider.ECOIndeterminateBatchException;
import cn.dancingsnow.neoecoae.compat.proghatches.ProgrammableHatchCrafting;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchAdmission;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchExecutor;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchMode;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingCpuHelper;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ECONativeBatchDispatch;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingService;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.IPatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativeCraftingProvider;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativePatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cpw.mods.fml.common.FMLCommonHandler;

/**
 * Line-by-line port of GTNH AE2 {@code CraftingCPUCluster#updateCraftingLogic}/{@code #executeCrafting}
 * (rv3-beta-990-GTNH) for jobs planned by AE2's own planner.
 *
 * <p>
 * Such a job must behave exactly like it would on a native crafting CPU with as many co-processors as the ECO host
 * pools: the native medium list, busy/blocking checks, round-robin, substitution, tunnel expansion, power, fake
 * crafting and the three-tick operation window are all reproduced here. Linear processing pushes to real media go
 * through {@link ECONativeBatchDispatch} with the same adaptive doubling as ECO-planned jobs; FastPath stays off.
 * </p>
 */
final class ECOVanillaCraftingExecutor {

    /** Native medium list of a pattern ({@code CraftingGridCache#getMediums}). */
    @FunctionalInterface
    interface Mediums {

        List<ICraftingMedium> of(ICraftingPatternDetails details);
    }

    /** The two DualityInterface-specific branches of the native loop. */
    interface MediumTraits {

        MediumTraits NATIVE = new MediumTraits() {

            @Override
            public boolean isFakeCraftingMode(ICraftingMedium medium) {
                return medium instanceof DualityInterface && ((DualityInterface) medium).isFakeCraftingMode();
            }

            @Override
            public int patternCapacityUpgrades(ICraftingMedium medium) {
                return medium instanceof DualityInterface
                    ? ((DualityInterface) medium).getInstalledUpgrades(Upgrades.PATTERN_CAPACITY)
                    : 0;
            }
        };

        boolean isFakeCraftingMode(ICraftingMedium medium);

        int patternCapacityUpgrades(ICraftingMedium medium);

        /**
         * The crafting table handed to the medium: natively {@code new MEInventoryCrafting(new ContainerNull(), w, h)}.
         */
        default MEInventoryCrafting newTable(int width, int height) {
            return new MEInventoryCrafting(new ContainerNull(), width, height);
        }
    }

    private final ECOCraftingCPULogic host;
    private final MediumTraits traits;
    private final ECOCraftingEnergyTransaction energy;
    private final ECOProcessingPatternDispatcher processing;
    private final int[] usedOps = new int[3];
    private final HashSet<ICraftingMedium> knownBusyMediums = new HashSet<>();
    private final HashMap<ICraftingPatternDetails, List<ICraftingMedium>> parallelismProvider = new HashMap<>();
    private final Map<IPatternDetails, ECOExecutionTaskProgress> workableTasks = new LinkedHashMap<>();
    private int remainingOperations;
    private boolean somethingChanged;
    /*
     * Native AE2 recomputes the final pattern on every push by scanning all tasks; with large plans that scan
     * dominated the server thread. The lookup only depends on the job's task keys, so it is cached per job and task
     * revision, and per-pattern match results are memoised alongside it.
     */
    private ExecutingCraftingJob finalPatternJob;
    private int finalPatternRevision;
    private ICraftingPatternDetails finalPattern;
    private final java.util.IdentityHashMap<ICraftingPatternDetails, Boolean> finalPatternMatches = new java.util.IdentityHashMap<>();
    /** Wall-clock deadline of the current tick, or {@link Long#MAX_VALUE} when the guard is disabled. */
    private long tickDeadline = Long.MAX_VALUE;
    private boolean timeBudgetHit;
    private int tickStartedOperations;
    private int consumedAtBudgetStop;
    /** Native view of the CPU inventory for {@code findFuzzy}; rebuilt lazily once per executeCrafting pass. */
    private IItemList<IAEItemStack> fuzzyView;

    ECOVanillaCraftingExecutor(ECOCraftingCPULogic host, ECOCraftingEnergyTransaction energy,
        ECOProcessingPatternDispatcher processing) {
        this.host = host;
        this.traits = MediumTraits.NATIVE;
        this.energy = energy;
        this.processing = processing;
    }

    void reset() {
        Arrays.fill(usedOps, 0);
        knownBusyMediums.clear();
        parallelismProvider.clear();
        workableTasks.clear();
        fuzzyView = null;
        finalPatternJob = null;
        finalPattern = null;
        finalPatternMatches.clear();
    }

    /** {@code CraftingCPUCluster#updateCraftingLogic} after the native completion/cancel preamble. */
    void tick(ExecutingCraftingJob job, IEnergyGrid eg, CraftingGridCache cc, World world, int accelerator,
        ICraftingService service) {
        tick(job, eg, cc::getMediums, cc, world, accelerator, service);
    }

    /** @param tunnels the cache resolving tunnel patterns; null expands nothing, as natively without a cache */
    void tick(ExecutingCraftingJob job, IEnergyGrid eg, Mediums mediums, CraftingGridCache tunnels, World world,
        int accelerator, ICraftingService service) {
        if (job.tasks.isEmpty()) return;

        long operations = (long) Math.max(0, accelerator) + 1L - ((long) usedOps[0] + usedOps[1] + usedOps[2]);
        remainingOperations = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, operations));
        final int started = remainingOperations;
        long budgetMs = cn.dancingsnow.neoecoae.platform.forge.PlanningSettings.Crafting.vanillaCpuTickTimeBudgetMs;
        tickDeadline = budgetMs > 0 ? System.nanoTime() + budgetMs * 1_000_000L : Long.MAX_VALUE;
        timeBudgetHit = false;
        tickStartedOperations = started;
        consumedAtBudgetStop = 0;

        // Shallow copy tasks so we may remove them after visiting
        workableTasks.clear();
        workableTasks.putAll(job.tasks);
        knownBusyMediums.clear();
        if (remainingOperations > 0) {
            do {
                somethingChanged = false;
                executeCrafting(job, eg, mediums, tunnels, world, service);
            } while (somethingChanged && remainingOperations > 0 && host.getJob() == job);
        }
        usedOps[2] = usedOps[1];
        usedOps[1] = usedOps[0];
        // A wall-clock stop must not be booked as spent operations, or the next two ticks would be starved too.
        usedOps[0] = timeBudgetHit ? consumedAtBudgetStop : started - remainingOperations;
        tickDeadline = Long.MAX_VALUE;

        knownBusyMediums.clear();
    }

    private void executeCrafting(ExecutingCraftingJob job, IEnergyGrid eg, Mediums mediums, CraftingGridCache cc,
        World world, ICraftingService service) {
        if (job.suspended) return;
        fuzzyView = null;

        final Iterator<Map.Entry<IPatternDetails, ECOExecutionTaskProgress>> craftingTaskIterator = workableTasks
            .entrySet()
            .iterator();

        tasks: while (craftingTaskIterator.hasNext()) {
            if (stopForTimeBudget()) return;
            final Map.Entry<IPatternDetails, ECOExecutionTaskProgress> craftingEntry = craftingTaskIterator.next();
            final IPatternDetails pattern = craftingEntry.getKey();
            final ECOExecutionTaskProgress progress = craftingEntry.getValue();

            if (progress.value <= 0 || !(pattern instanceof NativePatternDetails)) {
                job.clearScheduledReason(pattern);
                if (pattern instanceof NativePatternDetails)
                    parallelismProvider.remove(((NativePatternDetails) pattern).nativeDetails());
                craftingTaskIterator.remove();
                continue;
            }
            // A step the player explicitly paused from the ECO status page; never set automatically.
            if (job.isProcessingStepStopped(pattern)) {
                job.clearScheduledReason(pattern);
                craftingTaskIterator.remove();
                continue;
            }

            final ICraftingPatternDetails details = ((NativePatternDetails) pattern).nativeDetails();
            final boolean circuit = ECOProcessingPatternDispatcher.isCircuitPattern(pattern);
            appeng.util.ScheduledReason sr = null;
            List<ICraftingMedium> mediumsList = mediums.of(details);
            Map<ICraftingMedium, NativeCraftingProvider> rebound = java.util.Collections.emptyMap();
            if (mediumsList.isEmpty() && !details.isCraftable() && service != null) {
                rebound = new java.util.IdentityHashMap<>();
                mediumsList = new ArrayList<>();
                for (var provider : service.getProviders(pattern))
                    if (provider instanceof NativeCraftingProvider nativeProvider) {
                        var medium = nativeProvider.nativeMedium();
                        rebound.put(medium, nativeProvider);
                        mediumsList.add(medium);
                    }
            }
            job.recordProcessingProviderAvailability(pattern, !mediumsList.isEmpty());
            if (circuit && !job.vanillaFakeCrafting) {
                var output = pattern.getPrimaryOutput();
                var outputs = new KeyCounter();
                outputs.set(output.what(), output.amount());
                var request = new ECOCraftingDispatchRequest(
                    job,
                    null,
                    pattern,
                    new KeyCounter[0],
                    outputs,
                    new KeyCounter(),
                    progress.value,
                    host.getInventory(),
                    world);
                var counted = new ArrayList<NativeCraftingProvider>();
                var fallback = new ArrayList<ICraftingMedium>();
                for (var medium : mediumsList) {
                    if (stopForTimeBudget() || host.getJob() != job || job.suspended) return;
                    var provider = rebound.get(medium);
                    if (provider == null)
                        provider = new NativeCraftingProvider(medium, java.util.Collections.singletonList(pattern));
                    if (processing.tryInstantCircuitDispatch(request, provider, eg, ignored -> {}) > 0) {
                        if (host.getJob() != job || job.suspended) return;
                        somethingChanged = true;
                        fuzzyView = null;
                        continue tasks;
                    }
                    if (provider.supportsCircuitBatch(pattern)) counted.add(provider);
                    else fallback.add(medium);
                }
                for (var provider : counted) {
                    if (stopForTimeBudget() || host.getJob() != job || job.suspended) return;
                    if (!provider.isBusy() && processing.dispatchCircuitBatch(request, provider, eg, () -> {}) > 0) {
                        somethingChanged = true;
                        fuzzyView = null;
                        if (--remainingOperations <= 0 || host.getJob() != job) return;
                        continue tasks;
                    }
                    if (job.suspended) return;
                    sr = ECOProcessingPatternDispatcher.circuitRejectionReason(provider);
                }
                if (fallback.isEmpty()) {
                    job.setScheduledReason(pattern, sr != null ? sr : appeng.util.ScheduledReason.NO_TARGET);
                    craftingTaskIterator.remove();
                    continue;
                }
                mediumsList = fallback;
            }
            final List<IAEStack<?>> condensedInputs = getExpandedCondensedInputs(details, cc);
            // Native AE2 throws here; a broken tunnel must stall only its own task instead of the server tick.
            if (condensedInputs == null || !canCraft(details, condensedInputs, world)) {
                job.setScheduledReason(pattern, appeng.util.ScheduledReason.NOT_ENOUGH_INGREDIENTS);
                craftingTaskIterator.remove(); // No need to revisit this task on next executeCrafting this tick
                continue;
            }

            boolean pushedPattern = false;
            boolean didPatternCraft;

            List<ICraftingMedium> mediumListCheck = null;

            if (mediumsList.size() > 1) {
                mediumListCheck = parallelismProvider.getOrDefault(details, new ArrayList<>(mediumsList));
                if (circuit || !rebound.isEmpty()) mediumListCheck.retainAll(mediumsList);
            }

            doWhileCraftingLoop: do {
                MEInventoryCrafting craftingInventory = null;
                didPatternCraft = false;

                if (mediumListCheck != null) {
                    if (mediumListCheck.isEmpty()) {
                        mediumListCheck = new ArrayList<>(mediumsList);
                    } else {
                        mediumsList = new ArrayList<>(mediumListCheck);
                    }
                }

                for (final ICraftingMedium medium : mediumsList) {
                    if (mediumListCheck != null) mediumListCheck.remove(medium);

                    if (progress.value <= 0 || knownBusyMediums.contains(medium)) {
                        continue;
                    }

                    if (medium.isBusy()) {
                        knownBusyMediums.add(medium);
                        sr = medium.getScheduledReason();
                        continue;
                    }

                    var reboundProvider = rebound.get(medium);
                    var published = reboundProvider == null ? (NativePatternDetails) pattern
                        : reboundProvider.nativePatternFor(pattern);
                    var liveDetails = published.nativeDetails();
                    // A final push to a fake-crafting interface must stay native so the card is honoured.
                    boolean batchCandidate = craftingInventory == null && progress.value > 1
                        && !job.vanillaFakeCrafting
                        && !(traits.isFakeCraftingMode(medium) && isFinalPattern(job, details));
                    if (batchCandidate && ECONativeBatchDispatch.canBatch(medium, published)) {
                        var ramp = ECONativeBatchDispatch.ramp(medium, liveDetails);
                        long tick = cn.dancingsnow.neoecoae.platform.minecraft.TickClock.currentTick();
                        long accepted = tryBatchPush(job, published, medium, ramp, tick, progress.value, eg, cc, world);
                        if (job.suspended) return;
                        if (accepted == 0 && !ramp.canFallback(tick)) {
                            sr = medium.getScheduledReason();
                            continue;
                        }
                        if (accepted > 0) {
                            somethingChanged = true;
                            remainingOperations--;
                            pushedPattern = didPatternCraft = true;
                            fuzzyView = null;
                            host.getProcessingMonitor()
                                .dispatchedNative(job.link.getCraftingID(), medium, details);
                            for (var output : details.getCondensedAEOutputs()) {
                                var key = AEKey.fromNative(output);
                                if (key != null) job.batchedOutputs.add(key);
                                await(
                                    job,
                                    output.copy()
                                        .setStackSize(Math.multiplyExact(output.getStackSize(), accepted)),
                                    false);
                            }
                            progress.accept(accepted);
                            job.clearScheduledReason(pattern);
                            host.markCpuDirty();
                            ProgrammableHatchCrafting.completeAcceptedPush(medium);
                            if (host.getJob() != job) return;
                            if (remainingOperations == 0 || stopForTimeBudget()) {
                                if (mediumListCheck != null) parallelismProvider.put(details, mediumListCheck);
                                return;
                            }
                            if (progress.value <= 0) break doWhileCraftingLoop;
                            break;
                        }
                    }

                    // Find a valid craftingInventory for this craft. As natively, a table reused from a previous
                    // medium is pushed without a new power charge.
                    double sum = 0;
                    if (craftingInventory == null) {
                        final boolean craftable = details.isCraftable();
                        final List<IAEStack<?>> expandedInputs = craftable ? Arrays.asList(details.getAEInputs())
                            : getExpandedInputs(details, cc);
                        if (expandedInputs == null) break;

                        for (final IAEStack<?> anInput : expandedInputs) {
                            if (anInput != null) {
                                sum += (double) anInput.getStackSize() / anInput.getAmountPerUnit();
                            }
                        }
                        // upgraded interface uses more power
                        sum = mediumPower(medium, sum);

                        // check if there is enough power
                        if (eg.extractAEPower(sum, Actionable.SIMULATE, PowerMultiplier.CONFIG) < sum - 0.01) continue;

                        boolean inputExempt = NativePatternDetails.mightHaveEmptyInputs(details);
                        craftingInventory = craftable || inputExempt ? traits.newTable(3, 3)
                            : traits.newTable(expandedInputs.size(), 1);

                        // Check if all items can be used for crafting.
                        boolean found = inputExempt;
                        for (int x = 0; x < expandedInputs.size(); x++) {
                            // Programmable Hatches' MixinCanCraftExempt supplies an empty MEInvDummy for these
                            // provider-owned recipes. Its zero-sized apple is a marker, never a real ingredient.
                            if (inputExempt) break;
                            final IAEStack<?> slotInput = expandedInputs.get(x);
                            if (slotInput != null) {
                                found = false;
                                for (IAEStack<?> ias : getExtractItems(slotInput, details, world)) {
                                    IAEStack<?> tempStack = ias.copy();
                                    if (craftable && !details.isValidItemForSlot(x, tempStack, world)) continue;

                                    final IAEStack<?> aes = extract(tempStack, Actionable.MODULATE);
                                    if (aes != null) {
                                        found = true;
                                        craftingInventory.setInventorySlotContents(x, aes);
                                        if (!details.canBeSubstitute()
                                            && aes.getStackSize() == slotInput.getStackSize()) {
                                            postChange(slotInput);
                                            break;
                                        } else {
                                            postChange(aes);
                                        }
                                    }
                                }
                                if (!found) {
                                    break;
                                }
                            }
                        }

                        if (!found) {
                            // put stuff back.
                            returnItems(craftingInventory);
                            craftingInventory = null;
                            break;
                        }
                    }

                    boolean accepted;
                    try {
                        accepted = medium.pushPattern(liveDetails, craftingInventory);
                    } catch (RuntimeException | Error failure) {
                        if (!circuit) throw failure;
                        job.failPermanently("AMBIGUOUS_CIRCUIT_PROVIDER_OWNERSHIP");
                        host.markCpuDirty();
                        return;
                    }
                    if (accepted) {
                        eg.extractAEPower(sum, Actionable.MODULATE, PowerMultiplier.CONFIG);
                        somethingChanged = true;
                        remainingOperations--;
                        pushedPattern = true;
                        job.clearScheduledReason(pattern);
                        // Read-only side record for the status page; native push semantics are unchanged.
                        host.getProcessingMonitor()
                            .dispatchedNative(job.link.getCraftingID(), medium, details);

                        final boolean finalPush = isFinalPattern(job, details);
                        if (!job.vanillaFakeCrafting && finalPush) {
                            if (traits.isFakeCraftingMode(medium)) {
                                job.vanillaFakeCrafting = true;
                            }
                        }

                        if (job.vanillaFakeCrafting && finalPush) {
                            progress.accept(1);
                            host.markCpuDirty();

                            if (progress.value <= 0) {
                                parallelismProvider.remove(details);
                                craftingTaskIterator.remove();

                                performFakeCrafting(job, details);

                                break;
                            } else {
                                performFakeCrafting(job, details);

                                // Native AE2 keeps the same table for the next medium here.
                                continue;
                            }
                        }

                        // Process output items.
                        for (final IAEStack<?> outputItemStack : details.getCondensedAEOutputs()) {
                            await(job, outputItemStack, false);
                        }

                        if (details.isCraftable()) {
                            if (world instanceof WorldServer) FMLCommonHandler.instance()
                                .firePlayerCraftingEvent(
                                    Platform.getPlayer((WorldServer) world),
                                    details.getOutput(craftingInventory, world),
                                    craftingInventory);
                            for (int x = 0; x < craftingInventory.getSizeInventory(); x++) {
                                final ItemStack output = Platform.getContainerItem(craftingInventory.getStackInSlot(x));
                                if (output != null) {
                                    await(job, AEItemStack.create(output), true);
                                }
                            }
                        }

                        craftingInventory = null; // hand off complete!
                        didPatternCraft = true;
                        host.markCpuDirty();

                        progress.accept(1);
                        ProgrammableHatchCrafting.completeAcceptedPush(medium);
                        if (host.getJob() != job) return;
                        if (progress.value <= 0) {
                            // This craftingEntry is done.
                            break doWhileCraftingLoop;
                        }

                        if (remainingOperations == 0 || stopForTimeBudget()) {
                            if (mediumListCheck != null) parallelismProvider.put(details, mediumListCheck);
                            return;
                        }
                        // Smart blocking is fine sending the same recipe again.
                        if (medium.getBlockingMode() == BlockingMode.BLOCKING) break;

                        final List<IAEStack<?>> condensedInputsForRetry = getExpandedCondensedInputs(details, cc);
                        if (condensedInputsForRetry == null || !canCraft(details, condensedInputsForRetry, world)) {
                            sr = appeng.util.ScheduledReason.NOT_ENOUGH_INGREDIENTS;
                            break;
                        }
                    }

                    var reason = medium.getScheduledReason();
                    if (!circuit || reason != null && reason != appeng.util.ScheduledReason.UNDEFINED) sr = reason;
                }
                if (craftingInventory != null) {
                    // No suitable craftingInventory was found,
                    // put stuff back that was injected during the search.
                    returnItems(craftingInventory);
                }
            } while (didPatternCraft);

            if (mediumListCheck != null) parallelismProvider.put(details, mediumListCheck);

            if (progress.value > 0 && sr != null && sr != appeng.util.ScheduledReason.UNDEFINED) {
                job.setScheduledReason(pattern, sr);
            }

            if (!pushedPattern) {
                // If in all mediums no pattern was pushed,
                // no need to revisit this task on next executeCrafting this tick
                craftingTaskIterator.remove();
            }
        }
    }

    private double mediumPower(ICraftingMedium medium, double base) {
        int upgrades = traits.patternCapacityUpgrades(medium);
        return upgrades > 0 ? base * Math.pow(4.0, upgrades) : base;
    }

    /**
     * One visit of the shared adaptive ramp (the same {@link ECONativeBatchDispatch} ECO-planned jobs use): a fully
     * taken push doubles, a refused one halves, an occupied target waits a tick. The whole visit costs one native
     * operation, like one native push.
     * Returns the copies the medium now owns.
     */
    private long tryBatchPush(ExecutingCraftingJob job, NativePatternDetails pattern, ICraftingMedium medium,
        ECONativeBatchDispatch.Ramp ramp, long tick, long crafts, IEnergyGrid service, CraftingGridCache cache,
        World world) {
        if (ramp.begin(tick, ECONativeBatchDispatch.declaresScaledPatterns(medium)) == 0L) return 0;
        var details = pattern.nativeDetails();
        var inputs = new ArrayList<KeyCounter>();
        if (!NativePatternDetails.mightHaveEmptyInputs(details)) {
            var expanded = getExpandedInputs(details, cache);
            if (expanded == null) return 0;
            for (var input : expanded) {
                if (input == null) continue;
                var key = AEKey.fromNative(input);
                if (key == null || input.getStackSize() <= 0) return 0;
                var counter = new KeyCounter();
                counter.set(key, input.getStackSize());
                inputs.add(counter);
            }
        }
        var outputs = new KeyCounter();
        for (var output : pattern.getOutputs()) outputs.add(output.what(), output.amount());
        var perCopy = inputs.toArray(new KeyCounter[0]);
        var request = new ECOCraftingDispatchRequest(
            job,
            null,
            pattern,
            perCopy,
            outputs,
            new KeyCounter(),
            crafts,
            host.getInventory(),
            world);
        var provider = new NativeCraftingProvider(medium, java.util.Collections.singletonList(pattern));
        try {
            var planning = ECOBatchDispatchPlanning.prepare(request, provider);
            double onePower = mediumPower(medium, CraftingCpuHelper.calculatePatternPower(perCopy));
            long transportLimit = ECONativeBatchDispatch.copyLimit(perCopy);
            while (ramp.owned() < crafts && !medium.isBusy()) {
                long maxOffer = Math.min(ramp.offer(crafts - ramp.owned()), transportLimit);
                var plan = planning.plan(maxOffer, crafts - ramp.owned(), onePower, service, ECOBatchMode.LINEAR);
                if (plan == null) {
                    ramp.retryNextTick(tick);
                    break;
                }
                long offer = plan.craftCount();
                var visit = new ECONativeBatchDispatch.Visit[1];
                var admission = ECOBatchExecutor.execute(
                    plan,
                    request.inputs(),
                    request.outputs(),
                    request.remainders(),
                    request.inventory(),
                    world,
                    job.link.getCraftingID(),
                    () -> energy.reserve(service, onePower, plan.craftCount()),
                    batch -> {
                        visit[0] = ECONativeBatchDispatch
                            .dispatch(medium, pattern, batch.inputCounters(), batch.craftCount());
                        return switch (visit[0]) {
                            case FULL -> ECOBatchAdmission.accepted(batch.craftCount(), true);
                            case BUFFERED -> ECOBatchAdmission.accepted(batch.craftCount(), false);
                            default -> ECOBatchAdmission.rejected();
                        };
                    });
                // Local reservation or materialization failed: the medium gave no feedback.
                if (visit[0] == null) break;
                if (!ramp.record(offer, visit[0], tick)
                    || admission.status() == ECOBatchAdmission.Status.ACCEPTED && offer < maxOffer
                    || job.suspended
                    || host.getJob() != job) break;
            }
        } catch (ECOIndeterminateBatchException failure) {
            job.failPermanently("AMBIGUOUS_VANILLA_BATCH_PROVIDER_OWNERSHIP");
            host.markCpuDirty();
            return 0;
        } catch (RuntimeException failure) {
            job.failPermanently("VANILLA_BATCH_SETTLEMENT_FAILURE");
            host.markCpuDirty();
            throw failure;
        }
        return ramp.owned();
    }

    private boolean canCraft(ICraftingPatternDetails details, List<IAEStack<?>> condensedInputs, World world) {
        if (NativePatternDetails.mightHaveEmptyInputs(details)) return true;
        for (IAEStack<?> g : condensedInputs) {
            if (getExtractItems(g, details, world).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static List<IAEStack<?>> getExpandedCondensedInputs(ICraftingPatternDetails details,
        CraftingGridCache cache) {
        var expanded = NativePatternDetails.expandInputs(details, cache, true);
        return expanded == null ? null : Arrays.asList(expanded);
    }

    private static List<IAEStack<?>> getExpandedInputs(ICraftingPatternDetails details, CraftingGridCache cache) {
        var expanded = NativePatternDetails.expandInputs(details, cache, false);
        return expanded == null ? null : Arrays.asList(expanded);
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private List<IAEStack<?>> getExtractItems(IAEStack ingredient, ICraftingPatternDetails patternDetails,
        World world) {
        ArrayList<IAEStack<?>> list = new ArrayList<>();
        if (patternDetails.canSubstitute() && ingredient instanceof IAEItemStack) {
            final IAEItemStack aiss = (IAEItemStack) ingredient;
            for (IAEItemStack fuzz : fuzzyView().findFuzzy(aiss, FuzzyMode.IGNORE_ALL)) {
                if (!patternDetails.isCraftable() && available(fuzz) <= 0) continue;
                if (patternDetails.isCraftable()) {
                    final IAEStack<?>[] inputSlots = patternDetails.getAEInputs();
                    final IAEStack<?> finalIngredient = ingredient;
                    final int matchingSlot = IntStream.range(0, inputSlots.length)
                        .filter(idx -> inputSlots[idx] != null && Objects.equals(inputSlots[idx], finalIngredient))
                        .findFirst()
                        .orElse(-1);
                    if (matchingSlot < 0) {
                        continue;
                    }
                    if (!patternDetails.isValidItemForSlot(matchingSlot, fuzz, world)) {
                        // Skip invalid fuzzy matches
                        continue;
                    }
                }
                fuzz = fuzz.copy();
                fuzz.setStackSize(ingredient.getStackSize());
                final IAEStack<?> ais = extract(fuzz, Actionable.SIMULATE);

                if (ais != null && ais.getStackSize() == ingredient.getStackSize()) {
                    list.add(ais);
                    return list;
                } else if (ais != null && patternDetails.isCraftable()) {
                    ingredient = ingredient.copy();
                    ingredient.decStackSize(ais.getStackSize());
                    list.add(ais);
                }
            }
        } else {
            final IAEStack<?> extractItems = extract(ingredient, Actionable.SIMULATE);
            if (extractItems != null && extractItems.getStackSize() == ingredient.getStackSize()) {
                list.add(extractItems);
                return list;
            }
        }
        return list;
    }

    /** Native {@code MECraftingInventory#extractItems}: the available part of the request, or null. */
    private IAEStack<?> extract(IAEStack<?> request, Actionable mode) {
        AEKey key = AEKey.fromNative(request);
        if (key == null || request.getStackSize() <= 0) return null;
        long extracted = host.getInventory()
            .extract(key, request.getStackSize(), mode);
        if (extracted <= 0) return null;
        if (mode == Actionable.MODULATE) fuzzyView = null;
        return request.copy()
            .setStackSize(extracted);
    }

    private long available(IAEStack<?> stack) {
        AEKey key = AEKey.fromNative(stack);
        return key == null ? 0L : host.getInventory().list.get(key);
    }

    private IItemList<IAEItemStack> fuzzyView() {
        if (fuzzyView == null) {
            IItemList<IAEItemStack> view = AEApi.instance()
                .storage()
                .createItemList();
            for (var entry : host.getInventory().list) {
                if (entry.getKey() instanceof AEItemKey && entry.getLongValue() > 0) {
                    var stack = entry.getKey()
                        .toNative(entry.getLongValue());
                    if (stack instanceof IAEItemStack) view.add((IAEItemStack) stack);
                }
            }
            fuzzyView = view;
        }
        return fuzzyView;
    }

    private void returnItems(MEInventoryCrafting ic) {
        for (int x = 0; x < ic.getSizeInventory(); x++) {
            final IAEStack<?> aes = ic.getAEStackInSlot(x);
            if (aes != null) {
                AEKey key = AEKey.fromNative(aes);
                if (key != null && aes.getStackSize() > 0) host.getInventory()
                    .insert(key, aes.getStackSize(), Actionable.MODULATE);
            }
        }
        fuzzyView = null;
    }

    /** Native output handling: the CPU now waits for this stack (container items also extend the time estimate). */
    private void await(ExecutingCraftingJob job, IAEStack<?> stack, boolean container) {
        AEKey key = AEKey.fromNative(stack);
        if (key == null || stack.getStackSize() <= 0) return;
        job.waitingFor.insert(key, stack.getStackSize(), Actionable.MODULATE);
        if (container) job.timeTracker.addMaxItems(stack.getStackSize(), key.getType());
        host.postChange(key);
    }

    /**
     * Stops the current tick once its wall-clock budget is spent, at a point where no push is half done. Remaining
     * work resumes next tick exactly like an exhausted native operation budget.
     */
    private boolean stopForTimeBudget() {
        if (timeBudgetHit) return true;
        if (tickDeadline == Long.MAX_VALUE || System.nanoTime() < tickDeadline) return false;
        timeBudgetHit = true;
        consumedAtBudgetStop = Math.max(0, tickStartedOperations - remainingOperations);
        remainingOperations = 0;
        return true;
    }

    private void postChange(IAEStack<?> stack) {
        AEKey key = AEKey.fromNative(stack);
        if (key != null) host.postChange(key);
    }

    /**
     * Native {@code finalOutput#isFinalPattern}: the pattern whose condensed outputs equal those of the task producing
     * the requested output. Native stack equality is item/damage/NBT (fluid/NBT), i.e. {@link AEKey} equality.
     */
    private boolean isFinalPattern(ExecutingCraftingJob job, ICraftingPatternDetails details) {
        if (finalPatternJob != job || finalPatternRevision != job.tasksRevision) {
            finalPatternJob = job;
            finalPatternRevision = job.tasksRevision;
            finalPattern = finalPattern(job);
            finalPatternMatches.clear();
        }
        if (finalPattern == null) return false;
        Boolean cached = finalPatternMatches.get(details);
        if (cached == null) {
            cached = matchesFinalPattern(finalPattern, details);
            finalPatternMatches.put(details, cached);
        }
        return cached;
    }

    private static boolean matchesFinalPattern(ICraftingPatternDetails finalPattern, ICraftingPatternDetails details) {
        IAEStack<?>[] patternOutputs = finalPattern.getAEOutputs();
        IAEStack<?>[] outputs = details.getCondensedAEOutputs();
        if (patternOutputs == null || outputs.length != patternOutputs.length) return false;
        int matches = 0;
        for (IAEStack<?> aes : outputs) {
            AEKey key = AEKey.fromNative(aes);
            for (IAEStack<?> aes2 : patternOutputs) {
                if (key != null && key.equals(AEKey.fromNative(aes2))) matches++;
            }
        }
        return matches == patternOutputs.length;
    }

    /** Native {@code finalOutput#addOutputs}: the first task with a condensed output equal to the requested output. */
    private static ICraftingPatternDetails finalPattern(ExecutingCraftingJob job) {
        if (job.finalOutput == null) return null;
        AEKey requested = job.finalOutput.what();
        for (var pattern : job.tasks.keySet()) {
            if (!(pattern instanceof NativePatternDetails)) continue;
            var details = ((NativePatternDetails) pattern).nativeDetails();
            for (IAEStack<?> aes : details.getCondensedAEOutputs()) {
                if (requested.equals(AEKey.fromNative(aes))) return details;
            }
        }
        return null;
    }

    /** Native {@code finalOutput#performFakeCrafting}: the final product counts as delivered without returning. */
    private void performFakeCrafting(ExecutingCraftingJob job, ICraftingPatternDetails details) {
        if (job.finalOutput == null) return;
        AEKey finalKey = job.finalOutput.what();
        for (IAEStack<?> aes : details.getCondensedAEOutputs()) {
            AEKey key = AEKey.fromNative(aes);
            if (!finalKey.equals(key)) continue;
            long delivered = Math.min(aes.getStackSize(), Math.max(0L, job.remainingAmount));
            job.remainingAmount -= delivered;
            if (delivered > 0) job.timeTracker.decrementItems(delivered, key.getType());
            host.postChange(key);
        }
        host.markCpuDirty();
    }
}
