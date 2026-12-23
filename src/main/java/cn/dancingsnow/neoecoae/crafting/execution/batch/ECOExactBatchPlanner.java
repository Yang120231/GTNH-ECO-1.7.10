package cn.dancingsnow.neoecoae.crafting.execution.batch;

import java.math.BigInteger;
import java.util.Map;

import org.jetbrains.annotations.Nullable;

import cn.dancingsnow.neoecoae.api.me.ECOFastPathFacade;
import cn.dancingsnow.neoecoae.api.me.bigorder.ECOExactInventory;
import cn.dancingsnow.neoecoae.api.me.provider.ECOBatchDispatchContext;
import cn.dancingsnow.neoecoae.api.me.provider.ECOFastPathDispatchProvider;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;

/** Exact-order transaction; provider admission fixes the quantity before any resource is debited. */
public final class ECOExactBatchPlanner {

    private ECOExactBatchPlanner() {}

    public static @Nullable PreparedBatch prepare(ECOFastPathDispatchProvider provider, ECOBatchDispatchContext context,
        ECOExactInventory inventory, BigInteger requested, Map<AEKey, Long> protectedSeeds) {
        if (!inventory.isEnabled() || requested.signum() <= 0) return null;
        var initialRequest = requested;
        requested = limitByInventory(inventory, context, requested, protectedSeeds);
        requested = new ECOBatchPlanner().planExact(initialRequest, requested, initialRequest, initialRequest);
        if (requested.signum() <= 0) return null;
        var admission = provider.eco$prepareExactFastPath(context, requested);
        if (admission == null) return null;
        if (admission.craftCount()
            .compareTo(requested) > 0) throw new IllegalArgumentException("Provider exceeded exact allowance");
        var count = new ECOBatchPlanner().planExact(initialRequest, requested, admission.craftCount(), requested);
        if (!count.equals(admission.craftCount())) throw new IllegalArgumentException("Exact admission exceeds plan");
        return new PreparedBatch(
            inventory,
            admission,
            ECOExactInventory.totals(context.inputItems(), admission.craftCount()),
            ECOExactInventory.totals(context.outputs(), admission.craftCount()),
            ECOExactInventory.totals(context.containerItems(), admission.craftCount()));
    }

    static BigInteger limitByInventory(
            ECOExactInventory inventory,
            ECOBatchDispatchContext context,
            BigInteger requested,
            Map<AEKey, Long> protectedSeeds
    ) {
        var unitInputs = ECOExactInventory.totals(context.inputItems(), BigInteger.ONE);
        for (var input : unitInputs.entrySet()) {
            long reserved = protectedSeeds.getOrDefault(input.getKey(), 0L);
            var available = inventory.amount(input.getKey()).subtract(BigInteger.valueOf(reserved));
            if (available.signum() <= 0) {
                return BigInteger.ZERO;
            }
            requested = requested.min(available.divide(input.getValue()));
        }
        return requested;
    }

    public static final class PreparedBatch {

        private final ECOExactInventory inventory;
        private final ECOFastPathDispatchProvider.ExactPreparation admission;
        private final Map<AEKey, BigInteger> inputs;
        private final Map<AEKey, BigInteger> outputs;
        private final Map<AEKey, BigInteger> remainders;
        private boolean submitted;

        private PreparedBatch(ECOExactInventory inventory, ECOFastPathDispatchProvider.ExactPreparation admission,
            Map<AEKey, BigInteger> inputs, Map<AEKey, BigInteger> outputs, Map<AEKey, BigInteger> remainders) {
            this.inventory = inventory;
            this.admission = admission;
            this.inputs = inputs;
            this.outputs = outputs;
            this.remainders = remainders;
        }

        public BigInteger craftCount() {
            return admission.craftCount();
        }

        public Map<AEKey, BigInteger> outputs() {
            return outputs;
        }

        public Map<AEKey, BigInteger> remainders() {
            return remainders;
        }

        public boolean submit(ECOFastPathFacade.Reservation energy) {
            if (submitted) throw new IllegalStateException("Exact batch already submitted");
            submitted = true;
            return ECOBatchExecutor.executePrepared(
                inventory,
                cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.listOf(),
                inputs,
                energy,
                admission.dispatch()::getAsBoolean);
        }
    }
}
