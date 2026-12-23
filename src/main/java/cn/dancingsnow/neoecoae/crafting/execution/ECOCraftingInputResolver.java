package cn.dancingsnow.neoecoae.crafting.execution;

import net.minecraft.world.World;

import org.jetbrains.annotations.Nullable;

import cn.dancingsnow.neoecoae.platform.ae2.crafting.IPatternDetails;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;

/** ECO dispatch equivalent of AE2 input extraction with reload-aware remainder memoization. */
final class ECOCraftingInputResolver {

    private ECOCraftingInputResolver() {}

    /** The caller discards this preview and its output counters if any slot cannot be filled. */
    @Nullable
    static KeyCounter[] extractPatternInputsFromDisposablePreview(
            IPatternDetails details,
            ECOCraftingInputPreview preview,
            World level,
            KeyCounter expectedOutputs,
            KeyCounter expectedContainerItems,
            ECOCraftingRemainderCache remainderCache
    ) {
        var inputs = details.getInputs();
        KeyCounter[] inputHolder = new KeyCounter[inputs.length];

        for (int slot = 0; slot < inputs.length; slot++) {
            var input = inputs[slot];
            var extractedInputs = new KeyCounter();
            inputHolder[slot] = extractedInputs;
            long remainingMultiplier = input.getMultiplier();
            long primaryCrafts = preview.extractPrimaryInput(
                    input, remainingMultiplier, level,
                    extractedInputs, expectedContainerItems, remainderCache
            );
            if (primaryCrafts >= 0L) {
                if (primaryCrafts < remainingMultiplier) {
                    return null;
                }
                continue;
            }

            for (var template : preview.inputTemplates(input, level)) {
                if (preview.needsTemplateValidation() && !input.isValid(template.key(), level)) {
                    continue;
                }
                long extracted = preview.extractTemplates(template, remainingMultiplier);
                if (extracted <= 0L) {
                    continue;
                }
                extractedInputs.add(template.key(), extracted * template.amount());

                var remainder = remainderCache.get(input, template.key());
                if (remainder != null) {
                    expectedContainerItems.add(remainder, extracted);
                }

                remainingMultiplier -= extracted;
                if (remainingMultiplier == 0L) {
                    break;
                }
            }

            if (remainingMultiplier > 0L) {
                return null;
            }
        }

        for (var output : details.getOutputs()) {
            expectedOutputs.add(output.what(), output.amount());
        }
        return inputHolder;
    }
}
