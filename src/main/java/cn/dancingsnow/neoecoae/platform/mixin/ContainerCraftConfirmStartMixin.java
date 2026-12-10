package cn.dancingsnow.neoecoae.platform.mixin;

import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingJob;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.security.BaseActionSource;
import appeng.api.storage.data.IAEStack;
import appeng.container.implementations.ContainerCPUTable;
import appeng.container.implementations.ContainerCraftConfirm;
import appeng.container.implementations.CraftingCPUStatus;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.confirm.ECOCraftConfirmTracker;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.nativecpu.NativeECOCpu;

/**
 * AE2 auto-start submits from {@code detectAndSendChanges}, outside the ECO start packet. Guard that submission
 * the same way: a null link keeps AE2 on the confirmation screen, and the failure is reported there.
 */
@Mixin(value = ContainerCraftConfirm.class, remap = false)
public abstract class ContainerCraftConfirmStartMixin {

    /** Before the output sync, CPU matching and Shift+Cancel both need an absent stack, not an empty packet. */
    @Inject(method = "getItemToCraft", at = @At("HEAD"), cancellable = true, require = 1)
    private void neoecoae$unsyncedOutput(CallbackInfoReturnable<IAEStack<?>> cir) {
        if (((ContainerCraftConfirm) (Object) this).serializedItemToCraft.isEmpty()) cir.setReturnValue(null);
    }

    @Inject(method = "pushCraftedItemToPins", at = @At("HEAD"), cancellable = true, require = 0)
    private void neoecoae$omitTemporaryOrderPin(CallbackInfo ci) {
        var output = ((ContainerCraftConfirm) (Object) this).getItemToCraft();
        if (output != null && cn.dancingsnow.neoecoae.platform.ae2.crafting.TemporaryCraftingOrder
            .isOrder(cn.dancingsnow.neoecoae.platform.ae2.key.AEKey.fromNative(output))) ci.cancel();
    }

    @Inject(method = "cpuMatches", at = @At("HEAD"), cancellable = true, require = 1)
    private void neoecoae$rejectIncompatibleCpu(CraftingCPUStatus status, CallbackInfoReturnable<Boolean> cir) {
        var cpu = status.getServerCluster();
        var job = ((ContainerCraftConfirmAccessor) (Object) this).neoecoae$getResult();
        if (cpu != null && job != null
            && (cpu instanceof CraftingCPUCluster cluster && !cluster.isActive() || !job.supportsCPUCluster(cpu)))
            cir.setReturnValue(false);
        else if (cpu instanceof NativeECOCpu eco && job != null) cir.setReturnValue(
            ((ContainerCraftConfirm) (Object) this).getUsedBytes() > 0
                && status.allowMode() != appeng.api.config.CraftingAllow.ONLY_NONPLAYER
                && (eco.canMergeNativeJob(job) || eco.runtime()
                    .hasFreeThread()
                    && eco.runtime()
                        .submissionStorage() >= job.getByteTotal()));
    }

    @WrapOperation(
        method = "detectAndSendChanges()V",
        remap = true,
        at = @At(
            value = "INVOKE",
            target = "Lappeng/container/implementations/ContainerCPUTable;detectAndSendChanges(Lappeng/api/networking/IGrid;Ljava/util/List;)V",
            remap = false))
    private void neoecoae$selectDefaultCpu(ContainerCPUTable table, IGrid grid, List<?> crafters,
        Operation<Void> original) {
        int previous = table.selectedCpuSerial;
        original.call(table, grid, crafters);
        var container = (ContainerCraftConfirm) (Object) this;
        if ((previous == -1 || previous != table.selectedCpuSerial)
            && container.getPlayerInv().player instanceof EntityPlayerMP
            && ECOCraftConfirmTracker.managesCpuSelection(container))
            ECOCraftConfirmTracker.selectDefaultCpu(container);
    }

    @ModifyArg(
        method = "detectAndSendChanges()V",
        remap = true,
        at = @At(
            value = "INVOKE",
            target = "Lappeng/container/implementations/ContainerCraftConfirm;setNoCPU(Z)V",
            remap = false))
    private boolean neoecoae$requireMatchingCpu(boolean empty) {
        var container = (ContainerCraftConfirm) (Object) this;
        return empty || ECOCraftConfirmTracker.managesCpuSelection(container) && container.cpuTable.getCPUs()
            .stream()
            .noneMatch(container::cpuMatches);
    }

    @Inject(method = "startJob(Z)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void neoecoae$startConfirmedOrAutomatic(boolean followCraft, CallbackInfo ci) {
        if (ECOCraftConfirmTracker.handleNativeStart((ContainerCraftConfirm) (Object) this, followCraft)) ci.cancel();
    }

    @Redirect(
        method = "startJob(Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lappeng/api/networking/crafting/ICraftingGrid;submitJob(Lappeng/api/networking/crafting/ICraftingJob;Lappeng/api/networking/crafting/ICraftingRequester;Lappeng/api/networking/crafting/ICraftingCPU;ZLappeng/api/networking/security/BaseActionSource;Z)Lappeng/api/networking/crafting/ICraftingLink;"),
        require = 0)
    private ICraftingLink neoecoae$guardSubmit(ICraftingGrid grid, ICraftingJob job, ICraftingRequester requester,
        ICraftingCPU target, boolean prioritizePower, BaseActionSource source, boolean followCraft) {
        try {
            return grid.submitJob(job, requester, target, prioritizePower, source, followCraft);
        } catch (RuntimeException | LinkageError failure) {
            ECOCraftConfirmTracker.autoStartFailed((ContainerCraftConfirm) (Object) this, failure);
            return null;
        }
    }
}
