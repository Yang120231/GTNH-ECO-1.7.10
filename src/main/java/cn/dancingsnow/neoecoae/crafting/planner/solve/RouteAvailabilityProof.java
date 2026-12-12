package cn.dancingsnow.neoecoae.crafting.planner.solve;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

import cn.dancingsnow.neoecoae.crafting.planner.ECOCancellation;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;

/** First-firing overapproximation: a negative answer proves impossibility, a positive one proves nothing. */
final class RouteAvailabilityProof {

    private RouteAvailabilityProof() {}

    @com.github.bsideup.jabel.Desugar
    private record Slot(int recipe, int input) {}

    static boolean goalUnreachable(OptimisticSupplyModel model, PlannerInventorySnapshot stock,
        ECOCancellation cancellation) throws InterruptedException {
        Map<AEKey, BigInteger> finite = new HashMap<>();
        for (AEKey key : model.keys) {
            cancellation.checkpoint();
            if (!model.emitted.contains(key) && !stock.isUnbounded(key)) {
                finite.put(
                    key,
                    stock.amountOf(key)
                        .toBigInteger());
            }
        }
        if (!finite.containsKey(model.goal) || finite.get(model.goal)
            .signum() > 0) return false;
        int[] missing = new int[model.recipes.size()];
        boolean[][] satisfied = new boolean[model.recipes.size()][];
        var waiting = new java.util.HashMap<AEKey, java.util.List<Slot>>();
        var ready = new java.util.ArrayDeque<Integer>();
        for (int r = 0; r < model.recipes.size(); r++) {
            var recipe = model.recipes.get(r);
            satisfied[r] = new boolean[recipe.inputs()
                .size()];
            for (int i = 0; i < recipe.inputs()
                .size(); i++) {
                cancellation.checkpoint();
                var input = recipe.inputs()
                    .get(i);
                var firings = input.firings(finite, cancellation);
                if (firings == null || firings.signum() > 0) satisfied[r][i] = true;
                else {
                    missing[r]++;
                    for (var alternative : input.alternatives())
                        waiting.computeIfAbsent(alternative.key(), ignored -> new java.util.ArrayList<>())
                            .add(new Slot(r, i));
                }
            }
            if (missing[r] == 0) ready.add(r);
        }
        while (!ready.isEmpty()) {
            cancellation.checkpoint();
            for (AEKey output : model.recipes.get(ready.removeFirst())
                .outputs()
                .keySet()) {
                if (finite.remove(output) == null) continue;
                if (output.equals(model.goal)) return false;
                for (Slot slot : waiting
                    .getOrDefault(output, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.<Slot>listOf())) {
                    if (satisfied[slot.recipe()][slot.input()]) continue;
                    satisfied[slot.recipe()][slot.input()] = true;
                    if (--missing[slot.recipe()] == 0) ready.add(slot.recipe());
                }
            }
        }
        return true;
    }
}
