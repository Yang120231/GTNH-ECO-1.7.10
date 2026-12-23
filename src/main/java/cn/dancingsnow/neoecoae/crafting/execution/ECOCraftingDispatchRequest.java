package cn.dancingsnow.neoecoae.crafting.execution;

import net.minecraft.world.World;

import cn.dancingsnow.neoecoae.crafting.execution.batch.ECOBatchDispatchRequest;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.IPatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.inventory.ListCraftingInventory;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;

/** One candidate and its resolved, still-virtual input set for provider dispatch. */
@com.github.bsideup.jabel.Desugar
record ECOCraftingDispatchRequest(
        ExecutingCraftingJob job,
        ECOExecutionRuntime.DispatchCandidate candidate,
        IPatternDetails pattern,
        KeyCounter[] inputs,
        KeyCounter outputs,
        KeyCounter remainders,
        long allowedCrafts,
        ListCraftingInventory inventory,
        World level
) {
    ECOCraftingDispatchRequest withAllowedCrafts(long count) {
        if (count == allowedCrafts) {
            return this;
        }
        return new ECOCraftingDispatchRequest(
                job, candidate, pattern,
                inputs, outputs, remainders,
                count, inventory, level
        );
    }

    ECOCraftingDispatchRequest forSubmission(IPatternDetails executionPattern, ECOBatchDispatchRequest batch) {
        return new ECOCraftingDispatchRequest(
                job, candidate, executionPattern,
                batch.inputCounters(), batch.outputCounter(), batch.remainderCounter(),
                batch.craftCount(), inventory, level
        );
    }
}
