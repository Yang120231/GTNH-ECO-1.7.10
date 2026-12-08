package cn.dancingsnow.neoecoae.api.me.bigorder;

import java.math.BigInteger;
import java.util.function.LongUnaryOperator;

import cn.dancingsnow.neoecoae.crafting.planner.result.ECOPlanningResult;
import cn.dancingsnow.neoecoae.crafting.planner.result.PlanningStatus;

/** Submission allow-list: diagnostic shells never become execution plans. */
public final class ECOBigOrderAdmission {

    private static final BigInteger EXTRACTION_LIMIT = BigInteger.valueOf(Long.MAX_VALUE);

    private ECOBigOrderAdmission() {}

    /** Check current access without narrowing a parent's exact reservation to long. */
    public static boolean hasStoredAmount(BigInteger required, boolean unbounded, LongUnaryOperator simulate) {
        return (unbounded || required.compareTo(EXTRACTION_LIMIT) <= 0)
            && storedShortfall(required, unbounded, simulate).signum() == 0;
    }

    public static BigInteger storedShortfall(BigInteger required, boolean unbounded, LongUnaryOperator simulate) {
        if (required.signum() <= 0) return BigInteger.ZERO;
        long probe = required.min(EXTRACTION_LIMIT)
            .longValueExact();
        long available = Math.max(0L, Math.min(probe, simulate.applyAsLong(probe)));
        return unbounded && available == probe ? BigInteger.ZERO : required.subtract(BigInteger.valueOf(available));
    }

    public static boolean allows(PlanningStatus status, boolean forced) {
        return status == PlanningStatus.PLANNED_BUT_AMOUNT_UNREPRESENTABLE
            || forced && status == PlanningStatus.MISSING_ITEMS;
    }

    /** A forced shortage may wait for a fresh plan without executing the incomplete preview. */
    public static boolean waitsForMaterials(ECOPlanningResult result, boolean forced) {
        return forced && result != null && result.plan() != null && result.status() == PlanningStatus.MISSING_ITEMS;
    }

    public static boolean allows(ECOPlanningResult result, boolean forced) {
        if (result == null || result.plan() == null || !allows(result.status(), forced)) return false;
        if (result.components()
            .stream()
            .anyMatch(
                component -> component.cycleResult() != null && !component.cycleResult()
                    .executionCountsFit()
                    || component.status()
                        == cn.dancingsnow.neoecoae.crafting.planner.result.ComponentPlanningResult.Status.UNRESOLVED
                    || component.status()
                        == cn.dancingsnow.neoecoae.crafting.planner.result.ComponentPlanningResult.Status.UNSUPPORTED
                    || component.status()
                        == cn.dancingsnow.neoecoae.crafting.planner.result.ComponentPlanningResult.Status.SOLVED_NOT_EMITTED))
            return false;
        return forced || result.trace()
            .nodes()
            .stream()
            .noneMatch(
                node -> node.exactMissing()
                    .signum() > 0);
    }
}
