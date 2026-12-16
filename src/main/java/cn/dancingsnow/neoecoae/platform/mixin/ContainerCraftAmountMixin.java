package cn.dancingsnow.neoecoae.platform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import appeng.api.storage.data.IAEStack;
import appeng.container.implementations.ContainerCraftAmount;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.nativecpu.NativeECOPlanning;

@Mixin(value = ContainerCraftAmount.class, remap = false)
public abstract class ContainerCraftAmountMixin {

    @Inject(method = "setItemToCraft", at = @At("RETURN"), require = 1)
    private void neoecoae$prewarm(IAEStack<?> output, CallbackInfo ci) {
        var menu = (ContainerCraftAmount) (Object) this;
        try {
            NativeECOPlanning.prewarm(menu.getWorld(), menu.getGrid(), menu.getActionSrc(), output);
        } catch (RuntimeException unavailable) {
            org.apache.logging.log4j.LogManager.getLogger("NeoECOAE")
                .debug("Skipping crafting preview", unavailable);
        }
    }
}
