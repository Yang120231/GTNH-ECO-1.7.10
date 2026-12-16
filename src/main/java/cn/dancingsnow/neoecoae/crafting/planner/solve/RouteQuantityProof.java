package cn.dancingsnow.neoecoae.crafting.planner.solve;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import cn.dancingsnow.neoecoae.crafting.amount.PlannerAmount;
import cn.dancingsnow.neoecoae.crafting.planner.ECOCancellation;
import cn.dancingsnow.neoecoae.crafting.planner.ECOPlanningBudget;
import cn.dancingsnow.neoecoae.crafting.planner.compile.CompiledNetwork;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

/** Optimistic, exact-quantity proofs; unknown capacity always means infinity, never zero. */
final class RouteQuantityProof {

    private static final int MAX_REVISIONS = 65_536;
    private static final int MAX_BRANCH_PROOFS = 256;

    private RouteQuantityProof() {}

    static @Nullable PlannerAmount insufficientOutput(CompiledNetwork network, PlannerInventorySnapshot inventory,
        long requested, ECOCancellation cancellation) throws InterruptedException {
        Prepared prepared = prepare(network, inventory, cancellation);
        return prepared == null ? null
            : prepared.insufficientOutput(
                requested,
                cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.mapOf(),
                cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.setOf(),
                cancellation);
    }

    static @Nullable Prepared prepare(CompiledNetwork network, PlannerInventorySnapshot inventory,
        ECOCancellation cancellation) throws InterruptedException {
        OptimisticSupplyModel model = OptimisticSupplyModel.compile(network, cancellation);
        return model == null ? null : new Prepared(model, inventory, cancellation);
    }

    @com.github.bsideup.jabel.Desugar
    record Assessment(Prepared supply, boolean unreachable, @Nullable PlannerAmount insufficientOutput) {}

    /** Share one allowance across compilation and propagation before a dense cycle solve. */
    public static @Nullable Assessment beforeCycles(CompiledNetwork network, PlannerInventorySnapshot owned,
        long requested, ECOPlanningBudget parent) throws InterruptedException {
        var budget = parent.slice(400_000L, 500_000_000L);
        try {
            Prepared prepared = prepare(network, owned, budget);
            if (prepared == null) return null;
            // A self-growing loop may have no finite upper bound but still lack its first firing.
            if (prepared.goalUnreachable(budget)) return new Assessment(prepared, true, PlannerAmount.ZERO);
            return new Assessment(
                prepared,
                false,
                prepared
                    .propagate(requested, java.util.Collections.emptyMap(), java.util.Collections.emptySet(), budget));
        } catch (ECOPlanningBudget.Exhausted unknown) {
            parent.checkpoint();
            return null;
        }
    }

    static @Nullable Prepared prepareBounded(CompiledNetwork network, PlannerInventorySnapshot inventory,
        ECOPlanningBudget budget) throws InterruptedException {
        try {
            return prepare(network, inventory, budget.slice(200_000L, 50_000_000L));
        } catch (ECOPlanningBudget.Exhausted unknown) {
            budget.checkpoint();
            return null;
        }
    }

    /** Invocation-local immutable stock and structure; never reuses another order's numeric proof. */
    static final class Prepared {

        @com.github.bsideup.jabel.Desugar
        private record Branch(long requested, Map<AEKey, Integer> choices) {}

        private final OptimisticSupplyModel model;
        private final PlannerInventorySnapshot inventory;
        private final Map<AEKey, BigInteger> stock;
        private final Map<Branch, Boolean> branchProofs = new Object2ObjectOpenHashMap<>(MAX_BRANCH_PROOFS);

        private Prepared(OptimisticSupplyModel model, PlannerInventorySnapshot inventory, ECOCancellation cancellation)
            throws InterruptedException {
            this.model = model;
            this.inventory = inventory;
            this.stock = new Object2ObjectOpenHashMap<>(model.keys.size());
            for (AEKey key : model.keys) {
                cancellation.checkpoint();
                var amount = inventory.amountOf(key);
                if (amount.signum() > 0) stock.put(key, amount.toBigInteger());
            }
        }

        boolean goalUnreachable(ECOCancellation cancellation) throws InterruptedException {
            return RouteAvailabilityProof.goalUnreachable(model, inventory, cancellation);
        }

        boolean rejectsBranch(long requested, Map<AEKey, Integer> choices, Set<AEKey> fixed,
            ECOCancellation cancellation) throws InterruptedException {
            cancellation.checkpoint();
            var signature = new Object2IntOpenHashMap<AEKey>(Math.min(model.variableKeys.size(), fixed.size()));
            for (AEKey key : model.variableKeys) {
                if (fixed.contains(key)) signature.put(
                    key,
                    choices.getOrDefault(key, 0)
                        .intValue());
            }
            Branch branch = new Branch(requested, signature);
            Boolean cached = branchProofs.get(branch);
            if (cached != null) return cached;
            boolean rejected = insufficientOutput(requested, choices, fixed, cancellation) != null;
            if (branchProofs.size() < MAX_BRANCH_PROOFS) branchProofs.put(
                new Branch(requested, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.mapCopyOf(signature)),
                rejected);
            return rejected;
        }

        @Nullable
        PlannerAmount insufficientOutput(long requested, Map<AEKey, Integer> choices, Set<AEKey> fixed,
            ECOCancellation cancellation) throws InterruptedException {
            if (!(cancellation instanceof ECOPlanningBudget budget))
                return propagate(requested, choices, fixed, cancellation);
            boolean global = fixed.isEmpty();
            try {
                return propagate(
                    requested,
                    choices,
                    fixed,
                    budget.slice(global ? 200_000L : 25_000L, global ? 50_000_000L : 10_000_000L));
            } catch (ECOPlanningBudget.Exhausted unknown) {
                budget.checkpoint();
                return null;
            }
        }

        private @Nullable PlannerAmount propagate(long requested, Map<AEKey, Integer> choices, Set<AEKey> fixed,
            ECOCancellation cancellation) throws InterruptedException {
            if (requested <= 0) return null;
            Map<AEKey, BigInteger> finite = new Object2ObjectOpenHashMap<>(model.keys.size());
            ArrayDeque<AEKey> queue = new ArrayDeque<>(model.keys);
            Set<AEKey> queued = new ObjectOpenHashSet<>(model.keys);
            BigInteger target = BigInteger.valueOf(requested);
            int revisions = 0;
            while (!queue.isEmpty() && revisions++ < MAX_REVISIONS) {
                cancellation.checkpoint();
                AEKey key = queue.removeFirst();
                queued.remove(key);
                if (model.emitted.contains(key) || inventory.isUnbounded(key)) continue;
                BigInteger bound = stock.getOrDefault(key, BigInteger.ZERO);
                boolean infinite = false;
                for (var production : model.producers
                    .getOrDefault(key, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.listOf())) {
                    cancellation.checkpoint();
                    var recipe = production.recipe();
                    if (!recipe.allowed(choices, fixed)) continue;
                    BigInteger firings = null;
                    for (var input : recipe.inputs()) {
                        BigInteger allowed = input.firings(finite, cancellation);
                        if (allowed != null && (firings == null || allowed.compareTo(firings) < 0)) firings = allowed;
                        if (firings != null && firings.signum() == 0) break;
                    }
                    if (firings == null) infinite = true;
                    else bound = bound.add(firings.multiply(production.amount()));
                }
                if (infinite) continue;
                BigInteger previous = finite.get(key);
                if (previous != null && previous.compareTo(bound) <= 0) continue;
                finite.put(key, bound);
                if (key.equals(model.goal) && bound.compareTo(target) < 0) return PlannerAmount.of(bound);
                for (AEKey dependent : model.dependents
                    .getOrDefault(key, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.setOf())) {
                    if (queued.add(dependent)) queue.addLast(dependent);
                }
            }
            return null;
        }
    }
}
