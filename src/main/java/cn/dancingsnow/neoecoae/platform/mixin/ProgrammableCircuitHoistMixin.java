package cn.dancingsnow.neoecoae.platform.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import appeng.crafting.v2.CraftingContext;
import appeng.crafting.v2.resolvers.CraftableItemResolver.CraftFromPatternTask;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.nativecpu.NativeECOCpu;

@Pseudo
@Mixin(targets = "reobf.proghatches.ae.CircuitHoistTally", remap = false)
public abstract class ProgrammableCircuitHoistMixin {

    @Inject(method = "deliverInstantly", at = @At("HEAD"), cancellable = true, require = 0)
    private static void neoecoae$deferInstantDelivery(CraftingContext context, CraftingCPUCluster cpu,
        CraftFromPatternTask task, long crafts, CallbackInfoReturnable<Boolean> callback) {
        if (NativeECOCpu.isCollectingNativePlan(cpu)) callback.setReturnValue(false);
    }
}
