package cn.dancingsnow.neoecoae.crafting.execution;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.function.Consumer;

import org.jetbrains.annotations.Nullable;

import appeng.api.networking.energy.IEnergyGrid;
import appeng.util.ScheduledReason;
import cn.dancingsnow.neoecoae.crafting.adapter.ae2.ECOExactCraftingPlan;
import cn.dancingsnow.neoecoae.api.me.provider.ECOParallelCraftingProvider;
import cn.dancingsnow.neoecoae.compat.proghatches.ProgrammableHatchCrafting;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchAdmission;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchMode;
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
    private final ECOLinearBatchDispatch linear;

    ECOCraftingProviderDispatcher(
            ECOCraftingCPULogic owner,
            ECOCraftingFastPathDispatcher fastPath,
            ECOProcessingPatternDispatcher processing,
            ECOLinearBatchDispatch linear
    ) {
        this.owner = owner;
        this.fastPath = fastPath;
        this.processing = processing;
        this.linear = linear;
    }

    boolean isEligible(
            ICraftingProvider provider,
            IPatternDetails pattern,
            ECOCraftingDispatchBudget budget,
            ECOProcessingPatternDispatcher.ProbeState feedback
    ) {
        if (budget.canAttemptOrdinary() && feedback.singles.canSubmitSingle(budget.tick())) {
            return true;
        }
        return processing.mayAttemptScaled(provider, pattern, budget)
                || !NativeProviderAdapters.isEnabled(provider)
                        && (fastPath.supportsBatch(provider) || provider instanceof ECOParallelCraftingProvider);
    }

    /**
     * Smart doubling off: ordinary dispatch is capped at the host's actual parallelism (at most 16,384).
     * Counted virtual circuits do not go through physical-machine dispatch or its copy limit.
     */
    long dispatchLimit() {
        if (owner == null || owner.cpu == null) {
            return Long.MAX_VALUE;
        }
        var host = owner.cpu.getCluster();
        var controller = host instanceof cn.dancingsnow.neoecoae.multiblock.cluster.NEComputationCluster
            ? ((cn.dancingsnow.neoecoae.multiblock.cluster.NEComputationCluster) host).getController()
            : null;
        return controller == null ? Long.MAX_VALUE
            : cn.dancingsnow.neoecoae.blocks.entity.computation.ECOComputationSystemBlockEntity
                .smartDoublingDispatchLimit(controller.isNetworkSmartDoublingEnabled(), owner.cpu.getCoProcessors());
    }

    private static long liveTaskRemaining(ECOCraftingDispatchRequest request) {
        var progress = request.job().tasks.get(request.pattern());
        return progress == null ? 0L : Math.max(0L, progress.value);
    }

    private Result dispatchCircuits(
            ECOCraftingDispatchRequest request,
            Iterator<ICraftingProvider> providers,
            ArrayList<ICraftingProvider> fallback,
            ECOCraftingDispatchBudget budget,
            IEnergyGrid energyService,
            Consumer<ICraftingProvider> markProviderAttempt
    ) {
        // Instant dependency circuits take priority over counted queues and physical machines.
        var counted = new ArrayList<NativeCraftingProvider>();
        while (providers.hasNext()) {
            if (owner.getJob() != request.job() || request.job().suspended || !budget.canStartSubmission()) {
                return Result.none();
            }
            var provider = providers.next();
            long accepted = processing.tryInstantCircuitDispatch(request, provider, energyService, markProviderAttempt);
            if (accepted > 0) {
                return Result.accepted(accepted, true);
            }
            if (request.job().suspended) {
                return Result.none();
            }
            if (provider instanceof NativeCraftingProvider nativeProvider
                    && nativeProvider.supportsCircuitBatch(request.pattern())) {
                counted.add(nativeProvider);
            } else {
                fallback.add(provider);
            }
        }

        ScheduledReason rejectedReason = null;
        for (var provider : counted) {
            if (budget.remainingScaled() <= 0 || !budget.canStartSubmission()) {
                break;
            }
            if (owner.getJob() != request.job() || request.job().suspended) {
                return Result.none();
            }
            if (provider.isBusy()) {
                rejectedReason = ECOProcessingPatternDispatcher.circuitRejectionReason(provider);
                continue;
            }

            long remaining = Math.min(request.allowedCrafts(), liveTaskRemaining(request));
            int submissionsBefore = budget.remainingScaled();
            long accepted = processing.dispatchCircuitBatch(
                    request.withAllowedCrafts(remaining), provider, energyService,
                    () -> {
                        budget.recordScaledProbe();
                        markProviderAttempt.accept(provider);
                    }
            );
            if (accepted > 0) {
                return Result.accepted(accepted, true);
            }
            if (request.job().suspended) {
                return Result.none();
            }
            if (budget.remainingScaled() < submissionsBefore) {
                rejectedReason = ECOProcessingPatternDispatcher.circuitRejectionReason(provider);
            }
        }
        return Result.none(rejectedReason);
    }

    Result dispatchCandidate(
            ECOCraftingDispatchRequest originalRequest,
            ECOProviderCursor.Traversal traversal,
            ECOCraftingDispatchBudget budget,
            IEnergyGrid energyService,
            Consumer<ICraftingProvider> markProviderAttempt,
            ECOCraftingNormalPush normalPush
    ) {
        Iterator<ICraftingProvider> providers = traversal;
        ScheduledReason rejectedReason = null;
        if (ECOProcessingPatternDispatcher.isCircuitRequest(originalRequest)) {
            var fallback = new ArrayList<ICraftingProvider>();
            var circuits = dispatchCircuits(
                    originalRequest, providers, fallback,
                    budget, energyService, markProviderAttempt
            );
            if (circuits.accepted() || originalRequest.job().suspended
                    || owner.getJob() != originalRequest.job() || !budget.canStartSubmission()) {
                return circuits;
            }
            rejectedReason = circuits.scheduledReason();
            providers = fallback.iterator();
        }

        long cappedLimit = dispatchLimit();
        var request = originalRequest.withAllowedCrafts(Math.min(originalRequest.allowedCrafts(), cappedLimit));
        double singlePower = CraftingCpuHelper.calculatePatternPower(originalRequest.inputs());
        long remainingCrafts = request.allowedCrafts();
        long totalAccepted = 0L;
        boolean firstProvider = true;
        while (true) {
            if (providers != traversal && !firstProvider && !budget.hasTime()) {
                break;
            }
            firstProvider = false;
            remainingCrafts = Math.min(remainingCrafts, liveTaskRemaining(request));
            if (remainingCrafts <= 0L
                    || request.job().suspended
                    || owner.getJob() != request.job()
                    || !providers.hasNext()
                    || !budget.canStartSubmission()) {
                break;
            }

            var provider = providers.next();
            var liveRequest = request.withAllowedCrafts(remainingCrafts);
            var feedback = traversal.feedback(provider);
            boolean blocking = NativeProviderAdapters.isEnabled(provider);
            if (totalAccepted == 0L && !blocking && liveRequest.job().exactOrder) {
                var exact = fastPath.tryExactDispatch(
                        liveRequest, provider,
                        singlePower, energyService,
                        markProviderAttempt, cappedLimit
                );
                if (exact != null) {
                    return Result.accepted(ECOExactCraftingPlan.bounded(exact), true);
                }
                if (liveRequest.job().suspended || !budget.canStartSubmission()) {
                    return Result.none();
                }
            }

            // Blocking media may scale when the native transport permits it.
            boolean scaledProvider = processing.supportsScaledDispatchCached(
                    liveRequest, provider, feedback, budget.tick()
            );
            if (scaledProvider) {
                int submissions = budget.remainingScaled();
                if (submissions == 0) {
                    continue;
                }
                var ramp = feedback.ramp(provider, liveRequest.pattern());
                if (!ramp.canFallback(budget.tick())) {
                    continue;
                }
                if (ramp.canDispatch(budget.tick())) {
                    var planning = ECOBatchDispatchPlanning.prepare(liveRequest, provider);
                    long dispatchable = remainingCrafts;
                    if (dispatchable > 1 && traversal.hasUninspectedProviders()) {
                        // Share current stock and power before applying transport limits to individual receivers.
                        var supply = planning.plan(
                                Long.MAX_VALUE, dispatchable,
                                singlePower, energyService, ECOBatchMode.LINEAR
                        );
                        dispatchable = supply == null ? 0L : supply.craftCount();
                    }

                    // Each receiver needs at least two copies when the single-push budget is exhausted.
                    long availableShares = budget.canAttemptOrdinary() ? dispatchable : dispatchable / 2;
                    long maxReceivers = Math.min(submissions, availableShares);
                    long receivers = traversal.sharingProviders(
                            maxReceivers,
                            peer -> processing.canVisitScaled(liveRequest, peer, traversal.feedback(peer), budget)
                    );
                    long visitShare = JdkCompat.ceilDiv(dispatchable, receivers);
                    long accepted = processing.tryScaledDispatch(
                            liveRequest, provider,
                            planning, visitShare,
                            feedback, budget,
                            singlePower, energyService,
                            markProviderAttempt, normalPush
                    );
                    if (accepted > 0L) {
                        liveRequest.job().clearSingleProcessingReason(liveRequest.pattern());
                        totalAccepted += accepted;
                        remainingCrafts = dispatchable - accepted;
                        continue;
                    }
                    if (liveRequest.job().suspended || owner.getJob() != liveRequest.job()) {
                        break;
                    }
                    if (provider instanceof NativeCraftingProvider nativeProvider) {
                        var reason = nativeProvider.scheduledReason();
                        if (reason != ScheduledReason.UNDEFINED) {
                            rejectedReason = reason;
                        }
                    }
                    // Only a settled refusal with an available target permits ordinary fallback.
                    if (!ramp.canFallback(budget.tick()) || !budget.hasTime()) {
                        continue;
                    }
                }
            }

            if (totalAccepted > 0L) {
                continue;
            }

            var fastResult = blocking ? null
                    : fastPath.tryDispatch(liveRequest, provider, singlePower, energyService, markProviderAttempt);
            if (fastResult != null) {
                return Result.accepted(fastResult.acceptedCrafts(), true);
            }
            if (liveRequest.job().suspended || !budget.canStartSubmission()) {
                return Result.none();
            }

            if (!blocking) {
                var parallelResult = tryDispatchOrdinaryBatch(
                        liveRequest, provider,
                        singlePower, energyService,
                        budget, markProviderAttempt
                );
                if (parallelResult != null) {
                    liveRequest.job().clearSingleProcessingReason(liveRequest.pattern());
                    return parallelResult;
                }
            }

            if (!budget.canStartSubmission()
                    || !budget.canAttemptOrdinary()
                    || !feedback.singles.canSubmitSingle(budget.tick())) {
                continue;
            }

            var plan = ECOBatchDispatchPlanning.plan(
                    liveRequest, provider,
                    1, 1,
                    singlePower, energyService, ECOBatchMode.SINGLE
            );
            if (plan == null || scaledProvider && budget.remainingScaled() == 0) {
                continue;
            }

            boolean[] submitted = { false };
            Runnable acceptedSingle = () -> feedback.singles.acceptedSingle(
                    !(provider instanceof NativeCraftingProvider nativeProvider)
                            || (!nativeProvider.isSinglePushPerVisit()
                                    && nativeProvider.isScaledProcessingFullyInserted())
            );
            var admission = linear.execute(
                    liveRequest, provider, plan,
                    singlePower, energyService,
                    ECOLinearBatchDispatch.Path.ORDINARY,
                    batch -> {
                        markProviderAttempt.accept(provider);
                        budget.recordNormalProbe();
                        if (scaledProvider) {
                            budget.recordScaledProbe();
                        }
                        var single = liveRequest.forSubmission(batch.identity().originalPattern(), batch);
                        submitted[0] = true;
                        return normalPush.push(single, provider)
                                ? ECOBatchAdmission.accepted(1, false)
                                : ECOBatchAdmission.rejected();
                    },
                    acceptedSingle
            );
            if (admission.status() == ECOBatchAdmission.Status.INDETERMINATE) {
                return Result.none();
            }
            if (admission.status() == ECOBatchAdmission.Status.REJECTED) {
                if (submitted[0]) {
                    boolean busy = blocking || ECOProcessingPatternDispatcher.temporarilyUnavailable(provider);
                    feedback.singles.rejectedSingle(busy);
                    if (provider instanceof NativeCraftingProvider nativeProvider) {
                        var reason = nativeProvider.scheduledReason();
                        if (reason != ScheduledReason.UNDEFINED) {
                            rejectedReason = reason;
                        }
                    }
                }
                continue;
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
    private Result tryDispatchOrdinaryBatch(
            ECOCraftingDispatchRequest request,
            ICraftingProvider provider,
            double singlePower,
            IEnergyGrid energyService,
            ECOCraftingDispatchBudget budget,
            Consumer<ICraftingProvider> markProviderAttempt
    ) {
        if (!(provider instanceof ECOParallelCraftingProvider parallelProvider)) {
            return null;
        }

        int providerCapacity;
        try {
            providerCapacity = parallelProvider.eco$getAvailableParallelSlots();
        } catch (RuntimeException unavailable) {
            return null;
        }
        var plan = ECOBatchDispatchPlanning.plan(
                request, provider,
                providerCapacity, Long.MAX_VALUE,
                singlePower, energyService, ECOBatchMode.LINEAR
        );
        if (plan == null) {
            return null;
        }
        boolean single = plan.craftCount() == 1;
        if (single && !budget.canAttemptOrdinary()) {
            return null;
        }

        var admission = linear.execute(
                request, provider, plan,
                singlePower, energyService,
                ECOLinearBatchDispatch.Path.PARALLEL,
                batch -> {
                    markProviderAttempt.accept(provider);
                    if (single) {
                        budget.recordNormalProbe();
                    }
                    boolean accepted = parallelProvider.eco$pushPatternBatch(
                            batch.identity().originalPattern(),
                            batch.inputCounters(),
                            batch.craftCount(),
                            batch.jobId()
                    );
                    return accepted
                            ? ECOBatchAdmission.accepted(batch.craftCount(), false)
                            : ECOBatchAdmission.rejected();
                },
                () -> {}
        );
        if (admission.status() == ECOBatchAdmission.Status.INDETERMINATE) {
            return Result.none();
        }
        if (admission.status() == ECOBatchAdmission.Status.REJECTED) {
            return null;
        }
        return Result.accepted(admission.acceptedCrafts(), false);
    }

    @FunctionalInterface
    interface ECOCraftingNormalPush {

        boolean push(ECOCraftingDispatchRequest request, ICraftingProvider provider);
    }

    @com.github.bsideup.jabel.Desugar
    record Result(
            long acceptedCrafts,
            boolean accepted,
            boolean fastPath,
            @Nullable ScheduledReason scheduledReason
    ) {

        static Result accepted(long count, boolean fastPath) {
            return new Result(count, true, fastPath, null);
        }

        static Result none() {
            return new Result(0L, false, false, null);
        }

        static Result none(@Nullable ScheduledReason scheduledReason) {
            return new Result(0L, false, false, scheduledReason);
        }
    }
}
