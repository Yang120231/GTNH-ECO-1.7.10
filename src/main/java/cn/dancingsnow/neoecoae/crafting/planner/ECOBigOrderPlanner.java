package cn.dancingsnow.neoecoae.crafting.planner;

import java.util.Set;
import java.util.concurrent.Future;

import cn.dancingsnow.neoecoae.api.me.planning.ECOPlannerOptions;
import cn.dancingsnow.neoecoae.crafting.planner.result.ECOPlanningResult;
import cn.dancingsnow.neoecoae.crafting.planner.result.PlanningStatus;
import cn.dancingsnow.neoecoae.platform.ae2.grid.GridView;
import cn.dancingsnow.neoecoae.platform.ae2.grid.IActionSource;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;

/** Each invocation captures fresh inventory; unchanged provider structures may be reused across orders. */
public final class ECOBigOrderPlanner {

    private ECOBigOrderPlanner() {}

    public static Future<Answer> begin(GridView grid, AEKey goal, long maximum, long bytes, ECOPlannerOptions options,
        IActionSource action, Set<AEKey> extractionChecks) {
        var inventory = ECOPlannerInventory.capture(grid, action, extractionChecks);
        var session = new ECOCraftingPlannerService().createSession(
            grid.captureCraftingService(),
            goal,
            inventory,
            options.cyclePlanningEnabled(),
            options.ignorePatternSubstitutions(),
            options.fuzzyPlanningItemIds());
        return ECOPlanningExecutor.submit(
            () -> search(
                maximum,
                bytes,
                amount -> session.plan(
                    amount,
                    false,
                    ECOCancellation.firstSolution(
                        () -> {
                            if (Thread.currentThread()
                                .isInterrupted()) throw new InterruptedException();
                        }))));
    }

    @FunctionalInterface
    public interface Probe {

        ECOPlanningResult plan(long amount) throws InterruptedException;
    }

    @com.github.bsideup.jabel.Desugar
    public record Answer(ECOPlanningResult result, boolean capacity, boolean fatal) {}

    public static Answer search(long maximum, long bytes, Probe probe) throws InterruptedException {
        if (maximum <= 0 || bytes < 0) throw new IllegalArgumentException("Invalid segment bounds");
        long candidate = maximum;
        boolean capacity = false;
        ECOPlanningResult last;
        while (true) {
            if (Thread.currentThread()
                .isInterrupted()) throw new InterruptedException();
            last = probe.plan(candidate);
            if (last.status() == PlanningStatus.SUCCESS && last.plan() != null
                && !last.plan()
                    .simulation()
                && last.executionPlanError() == null) {
                if (last.plan()
                    .bytes() >= 0
                    && last.plan()
                        .bytes() <= bytes)
                    return new Answer(last, false, false);
                capacity = true;
            } else if (last.status() == PlanningStatus.PLANNED_BUT_AMOUNT_UNREPRESENTABLE) {
                capacity = true;
            } else if (last.status() != PlanningStatus.MISSING_ITEMS) {
                return new Answer(last, false, true);
            } else {
                capacity = false;
            }
            if (candidate == 1) return new Answer(last, capacity, false);
            // A wide plan can be dozens of halvings above the CPU's range. Use its byte
            // magnitude only to choose the next probe. Batch rounding, stock and seeds
            // make scaling the plan itself unsafe. Leave room to retry smaller quantities.
            int shift = 1;
            if (last.status() == PlanningStatus.PLANNED_BUT_AMOUNT_UNREPRESENTABLE && last.exactMissingItems()
                .isEmpty()
                && !last.exactPatternTimes()
                    .isEmpty()
                && bytes > 0) {
                int excess = last.theoreticalBytes()
                    .bitLength() - (Long.SIZE - Long.numberOfLeadingZeros(bytes));
                int halfBits = (Long.SIZE - Long.numberOfLeadingZeros(candidate)) / 2;
                shift = Math.max(1, Math.min(excess / 2, halfBits));
            }
            candidate = Math.max(1, candidate >>> shift);
        }
    }
}
