package cn.dancingsnow.neoecoae.crafting.planner;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cn.dancingsnow.neoecoae.crafting.planner.result.PlanningStatus;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.forge.PlanningSettings;

public final class ECOPlanningStageLogger implements AutoCloseable {

    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final ThreadLocal<ECOPlanningStageLogger> CURRENT = new ThreadLocal<>();

    private final ECOPlanningStageLogger previous = CURRENT.get();
    private final long request = NEXT_ID.incrementAndGet();
    private final long started = System.nanoTime();
    private final Map<String, long[]> stages = new LinkedHashMap<>();
    private final AEKey goal;
    private final long amount;
    private PlanningStatus status;

    private ECOPlanningStageLogger(AEKey goal, long amount) {
        this.goal = goal;
        this.amount = amount;
        CURRENT.set(this);
    }

    static ECOPlanningStageLogger open(AEKey goal, long amount) {
        return PlanningSettings.Crafting.ecoPlanningStageDebug ? new ECOPlanningStageLogger(goal, amount) : null;
    }

    public static long start() {
        return PlanningSettings.Crafting.ecoPlanningStageDebug ? System.nanoTime() : 0L;
    }

    public static void finish(String stage, long start) {
        if (start == 0L) return;
        var context = CURRENT.get();
        if (context == null) return;
        long[] totals = context.stages.computeIfAbsent(stage, ignored -> new long[2]);
        totals[0]++;
        totals[1] += System.nanoTime() - start;
    }

    void result(PlanningStatus status) {
        this.status = status;
    }

    @Override
    public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
        long elapsed = System.nanoTime() - started;
        Logger logger = LogManager.getLogger("neoecoae.planner");
        stages.forEach(
            (name, totals) -> logger.info(
                "[ECO-PLANNER-STAGE] request={} stage={} calls={} elapsedMs={}",
                request,
                name,
                totals[0],
                totals[1] / 1_000_000.0D));
        logger.info(
            "[ECO-PLANNER-STAGE] request={} stage=total elapsedMs={} status={} goal={} amount={}",
            request,
            elapsed / 1_000_000.0D,
            status,
            goal,
            amount);
    }
}
