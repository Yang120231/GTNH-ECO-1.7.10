package cn.dancingsnow.neoecoae.crafting.execution;

import java.util.function.Consumer;

import org.jetbrains.annotations.Nullable;

import appeng.api.config.Actionable;
import appeng.api.networking.energy.IEnergyGrid;
import appeng.util.ScheduledReason;
import cn.dancingsnow.neoecoae.api.me.pattern.ECOPatternWrappers;
import cn.dancingsnow.neoecoae.api.me.provider.ECOIndeterminateBatchException;
import cn.dancingsnow.neoecoae.compat.ae2.ECOProcessingExecutionPattern;
import cn.dancingsnow.neoecoae.compat.proghatches.ProgrammableHatchCrafting;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchAdmission;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchExecutor;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchMode;
import cn.dancingsnow.neoecoae.crafting.execution.fastpath.ECOBatchCraftingHelper;
import cn.dancingsnow.neoecoae.crafting.execution.fastpath.ECOFastPathStacks;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ECONativeBatchDispatch;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingProvider;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.IPatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativeCraftingProvider;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativePatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativeProviderAdapters;

/**
 * ECO learns physical processing capacity through {@link ECONativeBatchDispatch.Ramp}. Virtual circuit providers
 * take an explicit copy count instead of a multiplied input table; they never enter that ramp.
 *
 * <p>
 * The per-tick budget counts provider submissions, never crafts: one push carrying a billion copies costs one
 * attempt. Batch size comes from the task, materials, energy, cycle seeds, the target's capacity and numeric bounds.
 */
final class ECOProcessingPatternDispatcher {

    private static final long ELIGIBILITY_CACHE_TICKS = 10L;
    private final ECOCraftingCPULogic owner;
    private final ECOCraftingEnergyTransaction energy;
    private final ECOCraftingDispatchAccounting accounting;

    ECOProcessingPatternDispatcher(ECOCraftingCPULogic owner, ECOCraftingEnergyTransaction energy,
        ECOCraftingDispatchAccounting accounting) {
        this.owner = owner;
        this.energy = energy;
        this.accounting = accounting;
    }

    /** The batch lane is independent of the allowance for ordinary calls. */
    boolean mayAttemptScaled(ICraftingProvider provider, IPatternDetails pattern, ECOCraftingDispatchBudget budget) {
        return provider instanceof NativeCraftingProvider nativeProvider && (budget.remainingScaled() > 0
            && (nativeProvider.supportsScaledProcessing() || nativeProvider.supportsCircuitBatch(pattern))
            || nativeProvider.canDeliverCircuitInstantly(pattern));
    }

    boolean canVisitScaled(ECOCraftingDispatchRequest request, ICraftingProvider provider, ProbeState state,
        ECOCraftingDispatchBudget budget) {
        return budget.remainingScaled() > 0 && state.ramp(provider, request.pattern())
            .canDispatch(budget.tick()) && supportsScaledDispatchCached(request, provider, state, budget.tick());
    }

    boolean supportsScaledDispatchCached(ECOCraftingDispatchRequest request, ICraftingProvider provider,
        ProbeState state, long tick) {
        // Only pattern facts are cached. Target faces, locks and optimization opt-outs are always live.
        if (!(provider instanceof NativeCraftingProvider) || !scaledTransportAllowed(provider)) return false;
        if (state.eligibility == null || tick - state.eligibility.tick() >= ELIGIBILITY_CACHE_TICKS)
            state.eligibility = new Eligibility(tick, isScalablePattern(request.pattern()));
        return state.eligibility.supported();
    }

    static boolean isCircuitRequest(ECOCraftingDispatchRequest request) {
        return request.inputs().length == 0 && request.outputs()
            .size() == 1
            && request.remainders()
                .isEmpty()
            && isCircuitPattern(request.pattern());
    }

    static boolean isCircuitPattern(IPatternDetails pattern) {
        return pattern instanceof NativePatternDetails nativePattern && pattern.getInputs().length == 0
            && pattern.getOutputs()
                .size() == 1
            && ProgrammableHatchCrafting.isCircuitPattern(nativePattern.nativeDetails());
    }

    long tryInstantCircuitDispatch(ECOCraftingDispatchRequest request, ICraftingProvider provider, IEnergyGrid service,
        Consumer<ICraftingProvider> mark) {
        if (!(provider instanceof NativeCraftingProvider nativeProvider) || request.job().finalOutput == null
            || !nativeProvider.canDeliverCircuitInstantly(request.pattern())) return 0;
        var output = request.outputs()
            .iterator()
            .next();
        var key = output.getKey();
        long perCraft = output.getLongValue();
        if (perCraft <= 0 || key.matches(request.job().finalOutput)) return 0;
        long capacity = request.job().exactOrder ? Long.MAX_VALUE
            : (Long.MAX_VALUE - request.inventory().list.get(key)) / perCraft;
        var batch = ECOBatchDispatchPlanning
            .plan(request, provider, capacity, Long.MAX_VALUE, 0, service, ECOBatchMode.LINEAR);
        if (batch == null) return 0;
        long count = batch.craftCount();
        long amount = Math.multiplyExact(perCraft, count);
        mark.accept(provider);
        try {
            accounting.apply(request, scaledResult(request, count), () -> {
                if (owner.insertForJob(request.job().link.getCraftingID(), key, amount, Actionable.MODULATE) != amount)
                    throw new IllegalStateException("Instant circuit did not reach its CPU");
            }, provider);
        } catch (RuntimeException failure) {
            accounting.failPermanently(request, "INSTANT_CIRCUIT_SETTLEMENT_FAILURE");
            throw failure;
        }
        request.job()
            .clearSingleProcessingReason(request.pattern());
        return count;
    }

    long dispatchCircuitBatch(ECOCraftingDispatchRequest request, NativeCraftingProvider provider, IEnergyGrid service,
        Runnable mark) {
        long accepted;
        try {
            accepted = submitCircuitBatch(request, provider, service, energy, mark);
            if (accepted == 0) return 0;
            accounting.apply(request, scaledResult(request, accepted), () -> {}, provider);
            request.job()
                .clearSingleProcessingReason(request.pattern());
        } catch (ECOIndeterminateBatchException failure) {
            accounting.failPermanently(request, "AMBIGUOUS_CIRCUIT_PROVIDER_OWNERSHIP");
            return 0;
        } catch (RuntimeException failure) {
            accounting.failPermanently(request, "CIRCUIT_BATCH_SETTLEMENT_FAILURE");
            throw failure;
        }
        ProgrammableHatchCrafting.completeAcceptedPush(provider.nativeMedium());
        return accepted;
    }

    /** Both planners offer all legal copies in one native call. Only the int API and normal job/ledger limits apply. */
    private static long submitCircuitBatch(ECOCraftingDispatchRequest request, NativeCraftingProvider provider,
        IEnergyGrid service, ECOCraftingEnergyTransaction energy, Runnable mark) {
        var plan = ECOBatchDispatchPlanning
            .plan(request, provider, Integer.MAX_VALUE, Long.MAX_VALUE, 0, service, ECOBatchMode.LINEAR);
        if (plan == null) return 0;
        return ECOBatchExecutor.execute(
            plan,
            request.inputs(),
            request.outputs(),
            request.remainders(),
            request.inventory(),
            request.level(),
            request.job().link.getCraftingID(),
            () -> energy.reserve(service, 0, plan.craftCount()),
            batch -> {
                mark.run();
                int accepted = provider
                    .pushCircuitBatch(request.pattern(), batch.inputCounters(), Math.toIntExact(batch.craftCount()));
                return accepted == 0 ? ECOBatchAdmission.rejected() : ECOBatchAdmission.accepted(accepted, false);
            })
            .acceptedCrafts();
    }

    static ScheduledReason circuitRejectionReason(NativeCraftingProvider provider) {
        var reason = provider.scheduledReason();
        return reason == ScheduledReason.UNDEFINED ? ScheduledReason.SOMETHING_STUCK : reason;
    }

    /** One visit of the shared ramp: full pushes double, refusals halve, an occupied target waits a tick. */
    @Nullable
    ECOCraftingDispatchResult tryScaledDispatch(ECOCraftingDispatchRequest request, ICraftingProvider provider,
        ECOBatchDispatchPlanning.Prepared planning, long limit, ProbeState state, ECOCraftingDispatchBudget budget,
        double onePower, IEnergyGrid service, Consumer<ICraftingProvider> mark,
        ECOCraftingProviderDispatcher.ECOCraftingNormalPush normalPush) {
        if (limit <= 0 || !canVisitScaled(request, provider, state, budget)) return null;
        long tick = budget.tick();
        var nativeProvider = (NativeCraftingProvider) provider;
        var ramp = state.ramp(nativeProvider, request.pattern());
        if (ramp.begin(tick, ECONativeBatchDispatch.declaresScaledPatterns(nativeProvider.nativeMedium())) == 0L)
            return null;
        long transportLimit = nativeProvider.scaledProcessingCopyLimit(request.inputs());
        IPatternDetails cachedExecutionPattern = null;
        long cachedCopies = 0;
        while (ramp.owned() < limit && budget.remainingScaled() > 0
            && budget.canStartSubmission()
            && !provider.isBusy()
            && scaledTransportAllowed(provider)) {
            // Probes are real submissions: accepted chunks already own their share of the remaining order.
            long maxOffer = Math.min(ramp.offer(limit - ramp.owned()), transportLimit);
            var plan = planning.plan(maxOffer, limit - ramp.owned(), onePower, service, ECOBatchMode.LINEAR);
            if (plan == null) {
                ramp.retryNextTick(tick);
                break;
            }
            long offer = plan.craftCount();
            if (offer == 1 && !budget.canAttemptOrdinary()) break;
            if (cachedCopies != offer) {
                cachedExecutionPattern = offer == 1 ? request.pattern()
                    : new ECOProcessingExecutionPattern(request.pattern(), offer);
                cachedCopies = offer;
            }
            IPatternDetails executionPattern = cachedExecutionPattern;
            boolean[] pushed = new boolean[1];
            ECOBatchAdmission admission;
            try {
                admission = ECOBatchExecutor.execute(
                    plan,
                    request.inputs(),
                    request.outputs(),
                    request.remainders(),
                    request.inventory(),
                    request.level(),
                    request.job().link.getCraftingID(),
                    () -> energy.reserve(service, onePower, plan.craftCount()),
                    batch -> {
                        mark.accept(provider);

                        // Only this external API boundary needs an AE2 pattern-shaped execution view.
                        // The task, plan and accounting retain the original pattern identity.
                        if (executionPattern == null) return ECOBatchAdmission.rejected();
                        var scaledRequest = new ECOCraftingDispatchRequest(
                            request.job(),
                            request.candidate(),
                            executionPattern,
                            batch.inputCounters(),
                            batch.outputCounter(),
                            batch.remainderCounter(),
                            batch.craftCount(),
                            request.inventory(),
                            request.level());
                        budget.recordScaledProbe();
                        if (offer == 1) budget.recordNormalProbe();
                        pushed[0] = true;
                        return normalPush.push(scaledRequest, provider)
                            ? ECOBatchAdmission
                                .accepted(batch.craftCount(), nativeProvider.isScaledProcessingFullyInserted())
                            : ECOBatchAdmission.rejected();
                    });
            } catch (ECOIndeterminateBatchException failure) {
                accounting.failPermanently(request, "AMBIGUOUS_SCALED_PROVIDER_OWNERSHIP");
                break;
            } catch (RuntimeException failure) {
                accounting.failPermanently(request, "SCALED_BATCH_SETTLEMENT_FAILURE");
                throw failure;
            }
            if (admission.status() != ECOBatchAdmission.Status.ACCEPTED) {
                if (!pushed[0]) break; // Local reservation/materialization failed: no receiver feedback.
                // Occupied or locked target: retry next tick with the same size; a one-copy push would be refused too.
                var visit = temporarilyUnavailable(provider) ? ECONativeBatchDispatch.Visit.OCCUPIED
                    : ECONativeBatchDispatch.Visit.REJECTED;
                if (ramp.record(offer, visit, tick)) continue;
                break;
            }
            try {
                accounting.apply(request, scaledResult(request, admission.acceptedCrafts()), () -> {}, provider);
            } catch (RuntimeException failure) {
                accounting.failPermanently(request, "POST_ACCEPT_PROCESSING_ACCOUNTING_FAILURE");
                throw failure;
            }
            var visit = admission.canContinue() ? ECONativeBatchDispatch.Visit.FULL
                : ECONativeBatchDispatch.Visit.BUFFERED;
            // Once the offer stops growing, rotate instead of spending the rest of the tick on this receiver.
            if (!ramp.record(offer, visit, tick) || offer < maxOffer
                || request.job().suspended
                || owner.getJob() != request.job()) break;
        }
        return ramp.owned() > 0 ? scaledResult(request, ramp.owned()) : null;
    }

    private static ECOCraftingDispatchResult scaledResult(ECOCraftingDispatchRequest request, long copies) {
        return ECOCraftingDispatchResult.batch(
            copies,
            ECOBatchCraftingHelper.multiply(ECOFastPathStacks.copyCounter(request.outputs()), copies),
            ECOBatchCraftingHelper.multiply(ECOFastPathStacks.copyCounter(request.remainders()), copies));
    }

    /** Live safety checks (blocking mode, crafting lock, single-copy targets) decide; no class is special-cased. */
    static boolean scaledTransportAllowed(ICraftingProvider provider) {
        if (provider instanceof NativeCraftingProvider nativeProvider)
            return nativeProvider.allowsScaledWhileBlocking();
        return !NativeProviderAdapters.isEnabled(provider);
    }

    static boolean temporarilyUnavailable(ICraftingProvider provider) {
        try {
            return provider.isBusy()
                || provider instanceof NativeCraftingProvider nativeProvider && nativeProvider.wasRejectedByBlocking();
        } catch (RuntimeException | LinkageError noHint) {
            return true; // The rejection is settled; a missing diagnostic is not capacity feedback.
        }
    }

    // Cache only immutable pattern facts. Live interface settings, target faces and explicit queue ownership
    // have already been checked for this submission, including on a cache hit.
    private static boolean isScalablePattern(IPatternDetails pattern) {
        return ECOPatternWrappers.unwrap(pattern) == pattern && ECONativeBatchDispatch.isBatchablePattern(pattern);
    }

    @com.github.bsideup.jabel.Desugar
    private record Eligibility(long tick, boolean supported) {}

    /**
     * Per provider and pattern: the single-copy pacing survives visits of this job; the learned batch size lives in
     * {@link ECONativeBatchDispatch#ramp}, keyed by the physical medium, so it outlives the job and is shared with
     * AE2-planned jobs.
     */
    static final class ProbeState {

        final ECOCraftingDispatchStrategy singles = new ECOCraftingDispatchStrategy();
        private Eligibility eligibility;
        private ECONativeBatchDispatch.Ramp ramp;

        ECONativeBatchDispatch.Ramp ramp(ICraftingProvider provider, IPatternDetails pattern) {
            if (ramp == null) {
                var original = ECOPatternWrappers.unwrap(pattern);
                ramp = provider instanceof NativeCraftingProvider nativeProvider
                    && original instanceof NativePatternDetails
                        ? ECONativeBatchDispatch.ramp(
                            nativeProvider.nativeMedium(),
                            nativeProvider.nativePatternFor(original)
                                .nativeDetails())
                        : new ECONativeBatchDispatch.Ramp();
            }
            return ramp;
        }
    }
}
