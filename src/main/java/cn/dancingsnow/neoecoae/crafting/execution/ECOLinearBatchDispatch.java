package cn.dancingsnow.neoecoae.crafting.execution;

import appeng.api.networking.energy.IEnergyGrid;
import cn.dancingsnow.neoecoae.api.me.provider.ECOIndeterminateBatchException;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchAdmission;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchExecutor;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchPlan;
import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchProvider;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingProvider;

/** Settles linear offers against the original pattern, even when the receiver sees a scaled pattern. */
final class ECOLinearBatchDispatch {

    enum Path {
        ORDINARY,
        PARALLEL,
        SCALED
    }

    private final ECOCraftingEnergyTransaction energy;
    private final ECOCraftingDispatchAccounting accounting;

    ECOLinearBatchDispatch(ECOCraftingEnergyTransaction energy, ECOCraftingDispatchAccounting accounting) {
        this.energy = energy;
        this.accounting = accounting;
    }

    ECOBatchAdmission execute(
            ECOCraftingDispatchRequest request,
            ICraftingProvider provider,
            ECOBatchPlan plan,
            double singlePower,
            IEnergyGrid service,
            Path path,
            ECOBatchProvider submit,
            Runnable beforeNotifications
    ) {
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
                    () -> energy.reserve(service, singlePower, plan.craftCount()),
                    submit
            );
        } catch (ECOIndeterminateBatchException failure) {
            accounting.failPermanently(request, "AMBIGUOUS_" + path + "_PROVIDER_OWNERSHIP");
            return ECOBatchAdmission.indeterminate();
        } catch (RuntimeException failure) {
            accounting.failPermanently(request, path + "_BATCH_SETTLEMENT_FAILURE");
            throw failure;
        }

        if (admission.status() != ECOBatchAdmission.Status.ACCEPTED) {
            return admission;
        }

        try {
            var result = path == Path.ORDINARY
                    ? ECOCraftingDispatchResult.single(request.outputs(), request.remainders())
                    : ECOCraftingDispatchResult.linear(request, admission.acceptedCrafts());
            accounting.apply(request, result, beforeNotifications, provider);
        } catch (RuntimeException failure) {
            String source = path == Path.SCALED ? "PROCESSING" : path.name();
            accounting.failPermanently(request, "POST_ACCEPT_" + source + "_ACCOUNTING_FAILURE");
            throw failure;
        }
        return admission;
    }
}
