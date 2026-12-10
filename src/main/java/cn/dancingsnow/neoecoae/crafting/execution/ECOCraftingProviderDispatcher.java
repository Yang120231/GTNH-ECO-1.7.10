package cn.dancingsnow.neoecoae.crafting.execution;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.function.Consumer;

import org.jetbrains.annotations.Nullable;

import appeng.api.networking.energy.IEnergyGrid;
import cn.dancingsnow.neoecoae.api.me.provider.ECOIndeterminateBatchException;
import cn.dancingsnow.neoecoae.api.me.provider.ECOParallelCraftingProvider;
import cn.dancingsnow.neoecoae.compat.proghatches.ProgrammableHatchCrafting;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchAdmission;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchExecutor;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchMode;
import cn.dancingsnow.neoecoae.crafting.execution.fastpath.ECOBatchCraftingHelper;
import cn.dancingsnow.neoecoae.crafting.execution.fastpath.ECOFastPathStacks;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingCpuHelper;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingProvider;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.IPatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativeCraftingProvider;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativePatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativeProviderAdapters;
import cn.dancingsnow.neoecoae.platform.jdk.JdkCompat;

/**
 * Tries providers in the already-selected order. This is the boundary between task scheduling and provider-level
 * dispatch. Every selected lane plans and commits through execution.batch; this class only selects adapters
 * and applies the CPU ledger after acceptance. It does not own material or energy transactions.
 */
final class ECOCraftingProviderDispatcher {

    private final ECOCraftingCPULogic owner;
    private final ECOCraftingFastPathDispatcher fastPath;
    private final ECOProcessingPatternDispatcher processing;
    private final ECOCraftingEnergyTransaction energyTransaction;
    private final ECOCraftingDispatchAccounting accounting;

    ECOCraftingProviderDispatcher(ECOCraftingCPULogic owner, ECOCraftingFastPathDispatcher fastPath,
        ECOProcessingPatternDispatcher processing, ECOCraftingEnergyTransaction energyTransaction,
        ECOCraftingDispatchAccounting accounting) {
        this.owner = owner;
        this.fastPath = fastPath;
        this.processing = processing;
        this.energyTransaction = energyTransaction;
        this.accounting = accounting;
    }

    boolean isEligible(ICraftingProvider provider, IPatternDetails pattern, ECOCraftingDispatchBudget budget,
        ECOProcessingPatternDispatcher.ProbeState feedback) {
        if (budget.canAttemptOrdinary() && feedback.singles.canSubmitSingle(budget.tick())) return true;
        return processing.mayAttemptScaled(provider, pattern, budget) || !NativeProviderAdapters.isEnabled(provider)
            && (fastPath.supportsBatch(provider) || provider instanceof ECOParallelCraftingProvider);
    }

    /**
     * Smart doubling off: ordinary dispatch is capped at the host's actual parallelism (at most 16,384).
     * Counted virtual circuits do not go through physical-machine dispatch or its copy limit.
     */
    long dispatchLimit() {
        if (owner == null || owner.cpu == null) return Long.MAX_VALUE;
        var host = owner.cpu.getCluster();
        var controller = host instanceof cn.dancingsnow.neoecoae.multiblock.cluster.NEComputationCluster
            ? ((cn.dancingsnow.neoecoae.multiblock.cluster.NEComputationCluster) host).getController()
            : null;
        return controller == null ? Long.MAX_VALUE
            : cn.dancingsnow.neoecoae.blocks.entity.computation.ECOComputationSystemBlockEntity
                .smartDoublingDispatchLimit(controller.isNetworkSmartDoublingEnabled(), owner.cpu.getCoProcessors());
    }

    private static ECOCraftingDispatchRequest withAllowedCrafts(ECOCraftingDispatchRequest request,
        long allowedCrafts) {
        if (request.allowedCrafts() == allowedCrafts) return request;
        return new ECOCraftingDispatchRequest(
            request.job(),
            request.candidate(),
            request.pattern(),
            request.inputs(),
            request.outputs(),
            request.remainders(),
            allowedCrafts,
            request.inventory(),
            request.level());
    }

    private static long liveTaskRemaining(ECOCraftingDispatchRequest request) {
        var progress = request.job().tasks.get(request.pattern());
        return progress == null ? 0L : Math.max(0L, progress.value);
    }

    Result dispatchCandidate(ECOCraftingDispatchRequest originalRequest, ECOProviderCursor.Traversal traversal,
        ECOCraftingDispatchBudget budget, IEnergyGrid energyService, Consumer<ICraftingProvider> markProviderAttempt,
        ECOCraftingNormalPush normalPush) {
        Iterator<ICraftingProvider> providers = traversal;
        appeng.util.ScheduledReason rejectedReason = null;
        if (ECOProcessingPatternDispatcher.isCircuitRequest(originalRequest)) {
            var counted = new ArrayList<NativeCraftingProvider>();
            var fallback = new ArrayList<ICraftingProvider>();
            while (providers.hasNext()) {
                if (owner.getJob() != originalRequest.job() || originalRequest.job().suspended
                    || !budget.canStartSubmission()) return Result.none();
                var provider = providers.next();
                long accepted = processing
                    .tryInstantCircuitDispatch(originalRequest, provider, energyService, markProviderAttempt);
                if (accepted > 0) return Result.accepted(accepted, true);
                if (originalRequest.job().suspended) return Result.none();
                if (provider instanceof NativeCraftingProvider nativeProvider
                    && nativeProvider.supportsCircuitBatch(originalRequest.pattern())) counted.add(nativeProvider);
                else fallback.add(provider);
            }
            // Give an upgraded provider first chance at dependency circuits. Otherwise ask the real provider for
            // the whole count before applying physical-machine copy limits or sharing it among probe targets.
            for (var provider : counted) {
                if (budget.remainingScaled() <= 0 || !budget.canStartSubmission()) break;
                if (owner.getJob() != originalRequest.job() || originalRequest.job().suspended) return Result.none();
                if (provider.isBusy()) {
                    rejectedReason = ECOProcessingPatternDispatcher.circuitRejectionReason(provider);
                    continue;
                }
                var live = withAllowedCrafts(
                    originalRequest,
                    Math.min(originalRequest.allowedCrafts(), liveTaskRemaining(originalRequest)));
                int submissionsBefore = budget.remainingScaled();
                long accepted = processing.dispatchCircuitBatch(live, provider, energyService, () -> {
                    budget.recordScaledProbe();
                    markProviderAttempt.accept(provider);
                });
                if (accepted > 0) return Result.accepted(accepted, true);
                if (originalRequest.job().suspended) return Result.none();
                if (budget.remainingScaled() < submissionsBefore)
                    rejectedReason = ECOProcessingPatternDispatcher.circuitRejectionReason(provider);
            }
            providers = fallback.iterator();
        }
        long cappedLimit = dispatchLimit();
        var request = withAllowedCrafts(originalRequest, Math.min(originalRequest.allowedCrafts(), cappedLimit));
        double singlePower = CraftingCpuHelper.calculatePatternPower(originalRequest.inputs());

        long remainingCrafts = request.allowedCrafts();
        long totalAccepted = 0L;
        boolean firstProvider = true;
        while (true) {
            if (providers != traversal && !firstProvider && !budget.hasTime()) break;
            firstProvider = false;
            remainingCrafts = Math.min(remainingCrafts, liveTaskRemaining(request));
            if (remainingCrafts <= 0L || request.job().suspended
                || owner.getJob() != request.job()
                || !providers.hasNext()
                || !budget.canStartSubmission()) break;
            var provider = providers.next();
            var liveRequest = withAllowedCrafts(request, remainingCrafts);
            var feedback = traversal.feedback(provider);
            boolean blocking = NativeProviderAdapters.isEnabled(provider);
            if (totalAccepted == 0L && !blocking && liveRequest.job().exactOrder) {
                var exact = cappedLimit == Long.MAX_VALUE
                    ? fastPath.tryExactDispatch(liveRequest, provider, singlePower, energyService, markProviderAttempt)
                    : fastPath.tryExactDispatch(
                        liveRequest,
                        provider,
                        singlePower,
                        energyService,
                        markProviderAttempt,
                        cappedLimit);
                if (exact != null) return Result
                    .accepted(cn.dancingsnow.neoecoae.crafting.adapter.ae2.ECOExactCraftingPlan.bounded(exact), true);
                if (liveRequest.job().suspended || !budget.canStartSubmission()) return Result.none();
            }

            // Blocking media join the scaled lane too; eligibility still excludes known crafting locks.
            boolean scaledProvider = processing
                .supportsScaledDispatchCached(liveRequest, provider, feedback, budget.tick());
            if (scaledProvider) {
                int submissions = budget.remainingScaled();
                if (submissions == 0) {
                    // Exhausted submissions pause this pattern until the next tick; the provider did not fail.
                    continue;
                }
                if (!feedback.ramp(provider, liveRequest.pattern())
                    .canFallback(budget.tick())) continue;
                if (feedback.ramp(provider, liveRequest.pattern())
                    .canDispatch(budget.tick())) {
                    var planning = ECOBatchDispatchPlanning.prepare(liveRequest, provider);
                    long dispatchable = remainingCrafts;
                    if (dispatchable > 1 && traversal.hasUninspectedProviders()) {
                        // Split the stock and power actually available now, not the unfilled order. Do not apply
                        // this provider's transport cap to the whole pool; every chunk checks its own limits.
                        var supply = planning
                            .plan(Long.MAX_VALUE, dispatchable, singlePower, energyService, ECOBatchMode.LINEAR);
                        dispatchable = supply == null ? 0L : supply.craftCount();
                    }
                    // Do not turn a legal multi-copy submission into forbidden singles, or reserve shares for
                    // providers that cannot receive a submission this tick.
                    long maxReceivers = Math
                        .min(submissions, budget.canAttemptOrdinary() ? dispatchable : dispatchable / 2);
                    long receivers = traversal.sharingProviders(
                        maxReceivers,
                        peer -> processing.canVisitScaled(liveRequest, peer, traversal.feedback(peer), budget));
                    long visitShare = JdkCompat.ceilDiv(dispatchable, receivers);
                    var scaledProcessingResult = processing.tryScaledDispatch(
                        liveRequest,
                        provider,
                        planning,
                        visitShare,
                        feedback,
                        budget,
                        singlePower,
                        energyService,
                        markProviderAttempt,
                        normalPush);
                    if (scaledProcessingResult != null && scaledProcessingResult.acceptedCrafts() > 0L) {
                        liveRequest.job()
                            .clearSingleProcessingReason(liveRequest.pattern());
                        long accepted = scaledProcessingResult.acceptedCrafts();
                        totalAccepted += accepted;
                        remainingCrafts = dispatchable - accepted;
                        continue;
                    }
                    if (liveRequest.job().suspended || owner.getJob() != liveRequest.job()) {
                        break;
                    }
                    if (provider instanceof NativeCraftingProvider nativeProvider) {
                        var reason = nativeProvider.scheduledReason();
                        if (reason != appeng.util.ScheduledReason.UNDEFINED) rejectedReason = reason;
                    }
                    // Refused because the target is occupied or locked: a one-copy push would be refused too.
                    if (!feedback.ramp(provider, liveRequest.pattern())
                        .canFallback(budget.tick()) || !budget.hasTime()) continue;
                }
                // A scaled adapter is an optimization boundary. Its eligibility can be
                // valid while the live target rejects the current offer (stale target,
                // backpressure, or a version-specific transport mismatch). Do not let
                // that rejection suppress AE2's ordinary one-copy transaction; otherwise
                // an overloaded provider becomes completely undispatchable.
            }

            if (totalAccepted > 0L) {
                continue;
            }

            var fastResult = blocking ? null
                : fastPath.tryDispatch(liveRequest, provider, singlePower, energyService, markProviderAttempt);
            if (fastResult != null) {
                return Result.accepted(fastResult.acceptedCrafts(), true);
            }
            if (liveRequest.job().suspended || !budget.canStartSubmission()) return Result.none();

            var parallelResult = blocking ? null
                : tryDispatchOrdinaryBatch(
                    liveRequest,
                    provider,
                    singlePower,
                    energyService,
                    budget,
                    markProviderAttempt);
            if (parallelResult != null) {
                liveRequest.job()
                    .clearSingleProcessingReason(liveRequest.pattern());
                return parallelResult;
            }

            // A batch is an optional optimization. If it is unavailable, rejected, or dynamically ambiguous,
            // the same provider still receives the normal one-copy fallback.
            if (!budget.canStartSubmission() || !budget.canAttemptOrdinary()
                || !feedback.singles.canSubmitSingle(budget.tick())) {
                continue;
            }

            var plan = ECOBatchDispatchPlanning
                .plan(liveRequest, provider, 1, 1, singlePower, energyService, ECOBatchMode.SINGLE);
            if (plan == null) continue;

            if (scaledProvider && budget.remainingScaled() == 0) continue;
            boolean[] submitted = { false };
            ECOBatchAdmission admission;
            try {
                admission = ECOBatchExecutor.execute(
                    plan,
                    liveRequest.inputs(),
                    liveRequest.outputs(),
                    liveRequest.remainders(),
                    liveRequest.inventory(),
                    liveRequest.level(),
                    liveRequest.job().link.getCraftingID(),
                    () -> energyTransaction.reserve(energyService, singlePower, plan.craftCount()),
                    batch -> {
                        markProviderAttempt.accept(provider);
                        budget.recordNormalProbe();
                        if (scaledProvider) budget.recordScaledProbe();
                        var single = new ECOCraftingDispatchRequest(
                            liveRequest.job(),
                            liveRequest.candidate(),
                            batch.identity()
                                .originalPattern(),
                            batch.inputCounters(),
                            batch.outputCounter(),
                            batch.remainderCounter(),
                            batch.craftCount(),
                            liveRequest.inventory(),
                            liveRequest.level());
                        submitted[0] = true;
                        return normalPush.push(single, provider) ? ECOBatchAdmission.accepted(1, false)
                            : ECOBatchAdmission.rejected();
                    });
            } catch (ECOIndeterminateBatchException failure) {
                failAmbiguousDispatch(liveRequest, "ordinary");
                return Result.none();
            } catch (RuntimeException failure) {
                accounting.failPermanently(liveRequest, "ORDINARY_BATCH_SETTLEMENT_FAILURE");
                throw failure;
            }
            if (admission.status() != ECOBatchAdmission.Status.ACCEPTED) {
                if (submitted[0]) {
                    feedback.singles
                        .rejectedSingle(blocking || ECOProcessingPatternDispatcher.temporarilyUnavailable(provider));
                    if (provider instanceof NativeCraftingProvider nativeProvider) {
                        var reason = nativeProvider.scheduledReason();
                        if (reason != appeng.util.ScheduledReason.UNDEFINED) rejectedReason = reason;
                    }
                }
                continue;
            }
            try {
                accounting.apply(
                    liveRequest,
                    ECOCraftingDispatchResult.single(liveRequest.outputs(), liveRequest.remainders()),
                    () -> feedback.singles.acceptedSingle(
                        !(provider instanceof NativeCraftingProvider nativeProvider)
                            || (!nativeProvider.isSinglePushPerVisit()
                                && nativeProvider.isScaledProcessingFullyInserted())),
                    provider);
            } catch (RuntimeException failure) {
                accounting.failPermanently(liveRequest, "POST_ACCEPT_ORDINARY_ACCOUNTING_FAILURE");
                throw failure;
            }
            if (provider instanceof NativeCraftingProvider nativeProvider) {
                ProgrammableHatchCrafting.completeAcceptedPush(nativeProvider.nativeMedium());
                if (liveRequest.pattern() instanceof NativePatternDetails nativePattern
                    && !nativePattern.nativeDetails()
                        .isCraftable()) {
                    String reason = nativeProvider.singleCopyReason();
                    liveRequest.job()
                        .recordSingleProcessingReason(liveRequest.pattern(), reason == null ? "single_copy" : reason);
                }
            }
            return Result.accepted(1L, false);
        }

        return totalAccepted > 0L ? Result.accepted(totalAccepted, true) : Result.none(rejectedReason);
    }

    /**
     * Ordinary-path batch dispatch for providers that explicitly own a parallel queue. This does not use the
     * FastPath cache or any FastPath recipe proof; the provider validates the complete scaled input contract.
     */
    @Nullable
    private Result tryDispatchOrdinaryBatch(ECOCraftingDispatchRequest request, ICraftingProvider provider,
        double singlePower, IEnergyGrid energyService, ECOCraftingDispatchBudget budget,
        Consumer<ICraftingProvider> markProviderAttempt) {
        if (!(provider instanceof ECOParallelCraftingProvider parallelProvider)) {
            return null;
        }

        int providerCapacity;
        try {
            providerCapacity = parallelProvider.eco$getAvailableParallelSlots();
        } catch (RuntimeException unavailable) {
            return null;
        }
        var plan = ECOBatchDispatchPlanning
            .plan(request, provider, providerCapacity, Long.MAX_VALUE, singlePower, energyService, ECOBatchMode.LINEAR);
        if (plan == null) return null;
        boolean single = plan.craftCount() == 1;
        if (single && !budget.canAttemptOrdinary()) return null;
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
                () -> energyTransaction.reserve(energyService, singlePower, plan.craftCount()),
                batch -> {
                    markProviderAttempt.accept(provider);
                    if (single) budget.recordNormalProbe();
                    return parallelProvider.eco$pushPatternBatch(
                        batch.identity()
                            .originalPattern(),
                        batch.inputCounters(),
                        batch.craftCount(),
                        batch.jobId()) ? ECOBatchAdmission.accepted(batch.craftCount(), false)
                            : ECOBatchAdmission.rejected();
                });
        } catch (ECOIndeterminateBatchException failure) {
            failAmbiguousDispatch(request, "parallel");
            return Result.none();
        } catch (RuntimeException failure) {
            accounting.failPermanently(request, "PARALLEL_BATCH_SETTLEMENT_FAILURE");
            throw failure;
        }
        if (admission.status() != ECOBatchAdmission.Status.ACCEPTED) {
            return null;
        }
        long accepted = admission.acceptedCrafts();
        var result = ECOCraftingDispatchResult.batch(
            accepted,
            ECOBatchCraftingHelper.multiply(ECOFastPathStacks.copyCounter(request.outputs()), accepted),
            ECOBatchCraftingHelper.multiply(ECOFastPathStacks.copyCounter(request.remainders()), accepted));
        try {
            accounting.apply(request, result, () -> {}, provider);
        } catch (RuntimeException failure) {
            accounting.failPermanently(request, "POST_ACCEPT_PARALLEL_ACCOUNTING_FAILURE");
            throw failure;
        }
        return Result.accepted(accepted, false);
    }

    private void failAmbiguousDispatch(ECOCraftingDispatchRequest request, String path) {
        String reason = "AMBIGUOUS_" + path.toUpperCase(java.util.Locale.ROOT) + "_PROVIDER_OWNERSHIP";
        accounting.failPermanently(request, reason);
    }

    @FunctionalInterface
    interface ECOCraftingNormalPush {

        boolean push(ECOCraftingDispatchRequest request, ICraftingProvider provider);
    }

    @com.github.bsideup.jabel.Desugar
    record Result(long acceptedCrafts, boolean accepted, boolean fastPath,
        @Nullable appeng.util.ScheduledReason scheduledReason) {

        static Result accepted(long count, boolean fastPath) {
            return new Result(count, true, fastPath, null);
        }

        static Result none() {
            return new Result(0L, false, false, null);
        }

        static Result none(@Nullable appeng.util.ScheduledReason scheduledReason) {
            return new Result(0L, false, false, scheduledReason);
        }
    }
}
