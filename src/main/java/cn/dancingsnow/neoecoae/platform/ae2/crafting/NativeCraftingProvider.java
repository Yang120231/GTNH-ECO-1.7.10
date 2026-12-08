package cn.dancingsnow.neoecoae.platform.ae2.crafting;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.common.util.ForgeDirection;

import org.jetbrains.annotations.Nullable;

import appeng.api.networking.crafting.ICraftingMedium;
import appeng.api.util.IInterfaceViewable;
import appeng.container.ContainerNull;
import appeng.helpers.DualityInterface;
import appeng.helpers.IInterfaceHost;
import appeng.parts.AEBasePart;
import appeng.util.inv.MEInventoryCrafting;
import cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider.Target;
import cn.dancingsnow.neoecoae.blocks.entity.LargeWorkstationPatternProvider;
import cn.dancingsnow.neoecoae.compat.ae2.ECOProcessingExecutionPattern;
import cn.dancingsnow.neoecoae.compat.proghatches.ProgrammableHatchCrafting;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cn.dancingsnow.neoecoae.platform.gt.NativeGregTech;
import cn.dancingsnow.neoecoae.platform.minecraft.BlockPos;

/** Real native medium dispatch, retaining GTNH's generic item/fluid crafting table. */
public final class NativeCraftingProvider implements ICraftingProvider, NativeProviderAdapters.BlockingState,
    cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider {

    private final ICraftingMedium medium;
    private final List<IPatternDetails> patterns;
    private final @Nullable NativePatternDetails publishedPattern;

    public static ICraftingProvider wrap(ICraftingMedium medium, List<? extends IPatternDetails> patterns) {
        if (medium instanceof NativeSourceCraftingMedium source)
            return java.util.Objects.requireNonNull(source.sourceCraftingProvider(), "Native ECO provider");
        return new NativeCraftingProvider(medium, patterns);
    }

    static ICraftingProvider wrap(ICraftingMedium medium, NativePatternDetails requested,
        NativePatternDetails published) {
        if (medium instanceof NativeSourceCraftingMedium || requested == published)
            return wrap(medium, Collections.singletonList(requested));
        return new NativeCraftingProvider(medium, Collections.singletonList(requested), published);
    }

    public NativeCraftingProvider(ICraftingMedium medium, List<? extends IPatternDetails> patterns) {
        this(medium, patterns, null);
    }

    private NativeCraftingProvider(ICraftingMedium medium, List<? extends IPatternDetails> patterns,
        @Nullable NativePatternDetails publishedPattern) {
        this.medium = java.util.Objects.requireNonNull(medium);
        this.patterns = Collections.unmodifiableList(new ArrayList<>(patterns));
        this.publishedPattern = publishedPattern;
    }

    public ICraftingMedium nativeMedium() {
        return medium;
    }

    /** Physical pattern holder, including the face of a cable-mounted interface. Never probes a push target. */
    @Nullable
    public static Target patternProviderTarget(Object provider) {
        if (provider instanceof NativeCraftingProvider nativeProvider) provider = nativeProvider.nativeMedium();
        if (provider instanceof LargeWorkstationPatternProvider workstation)
            provider = workstation.getWorkstationInterface();
        // DualityInterface#getTile is null for parts; its host owns the actual cable tile and part face.
        if (provider instanceof DualityInterface duality) provider = duality.getHost();
        ForgeDirection side = provider instanceof AEBasePart part ? part.getSide() : null;
        TileEntity tile = provider instanceof IInterfaceViewable viewable ? viewable.getTileEntity()
            : provider instanceof TileEntity direct ? direct : NativeGregTech.hostTile(provider);
        if (tile == null || tile.isInvalid() || tile.getWorldObj() == null) return null;
        return new Target(
            tile.getWorldObj().provider.dimensionId,
            new BlockPos(tile.xCoord, tile.yCoord, tile.zCoord),
            side);
    }

    @Override
    public cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider.Target neoecoae$getProcessingTarget() {
        return medium instanceof cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider
            ? ((cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider) medium)
                .neoecoae$getProcessingTarget()
            : null;
    }

    @Override
    public java.util.List<cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider.Target> neoecoae$getProcessingTargets() {
        return processingTargets(medium);
    }

    /** Destinations of the last accepted push of a raw native medium; same rules as a wrapped provider. */
    public static java.util.List<cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider.Target> processingTargets(
        ICraftingMedium medium) {
        if (medium instanceof cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider)
            return ((cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider) medium)
                .neoecoae$getProcessingTargets();
        if (medium instanceof IInterfaceHost host) return processingTargets(host.getInterfaceDuality());
        if (medium instanceof NativeSourceCraftingMedium) {
            var source = ((NativeSourceCraftingMedium) medium).sourceCraftingProvider();
            return source instanceof cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider
                ? ((cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider) source)
                    .neoecoae$getProcessingTargets()
                : ownPosition(medium);
        }
        return ownPosition(medium);
    }

    /**
     * A medium that is itself the destination (GT's ME crafting input bus/buffer, other pattern hatches) records no
     * push targets; its own block is where the inputs went, and the status scan resolves its controllers from there.
     */
    private static java.util.List<cn.dancingsnow.neoecoae.api.me.diagnostics.ECOProcessingTargetProvider.Target> ownPosition(
        ICraftingMedium medium) {
        Target target = patternProviderTarget(medium);
        return target == null ? Collections.emptyList()
            : Collections.singletonList(new Target(target.dimension(), target.position()));
    }

    @Override
    public int getPatternPriority() {
        int priority = Integer.MIN_VALUE;
        for (var pattern : patterns) if (pattern instanceof NativePatternDetails) priority = Math.max(
            priority,
            ((NativePatternDetails) pattern).nativeDetails()
                .getPriority());
        return priority == Integer.MIN_VALUE ? 0 : priority;
    }

    @Override
    public List<IPatternDetails> getAvailablePatterns() {
        return patterns;
    }

    @Override
    public boolean isBusy() {
        return medium.isBusy();
    }

    @Override
    public boolean isBlocking() {
        return medium.getBlockingMode() != ICraftingMedium.BlockingMode.NONE;
    }

    /** Live safety checks only: whether this medium may take a multi-copy table right now. */
    public boolean supportsScaledProcessing() {
        return singleCopyReason() == null;
    }

    @Nullable
    public String singleCopyReason() {
        return ECONativeBatchDispatch.singleCopyReason(medium);
    }

    public boolean canDeliverCircuitInstantly(IPatternDetails pattern) {
        return pattern instanceof NativePatternDetails
            && ProgrammableHatchCrafting.canDeliverCircuitInstantly(medium, nativePatternFor(pattern).nativeDetails());
    }

    public boolean supportsCircuitBatch(IPatternDetails pattern) {
        return pattern instanceof NativePatternDetails
            && ProgrammableHatchCrafting.supportsCircuitBatch(medium, nativePatternFor(pattern));
    }

    public int pushCircuitBatch(IPatternDetails pattern, KeyCounter[] inputs, int copies) {
        var published = nativePatternFor(pattern);
        var table = ECONativeBatchDispatch.processingTable(published, inputs, 1);
        return table == null ? 0
            : ProgrammableHatchCrafting.pushCircuitBatch(medium, published.nativeDetails(), table, copies);
    }

    public NativePatternDetails nativePatternFor(IPatternDetails pattern) {
        return publishedPattern != null ? publishedPattern : (NativePatternDetails) pattern;
    }

    static boolean hasCraftingLock(appeng.helpers.DualityInterface medium) {
        return isCraftingLocked(medium.getConfigManager());
    }

    /** Any configured LOCK_CRAFTING_MODE other than NONE, whether or not it is currently holding the interface. */
    public static boolean isCraftingLocked(appeng.api.util.IConfigManager config) {
        if (config == null) return false;
        var mode = config.getSetting(appeng.api.config.Settings.LOCK_CRAFTING_MODE);
        return mode != null && mode != appeng.api.config.LockCraftingMode.NONE;
    }

    /**
     * Plain blocking accepts only one recipe set per empty target; smart blocking keeps accepting the same pattern.
     */
    public boolean allowsScaledWhileBlocking() {
        return !isSinglePushPerVisit() && supportsScaledProcessing();
    }

    /** Plain blocking accepts one push per empty target; smart blocking keeps accepting the same pattern. */
    public boolean isSinglePushPerVisit() {
        return medium.getBlockingMode() == ICraftingMedium.BlockingMode.BLOCKING;
    }

    public appeng.util.ScheduledReason scheduledReason() {
        var reason = medium.getScheduledReason();
        return reason == null ? appeng.util.ScheduledReason.UNDEFINED : reason;
    }

    /** Does the native rejection describe a transient blocker rather than the size of the offer? */
    public boolean wasRejectedByBlocking() {
        return ECONativeBatchDispatch.isOccupied(medium);
    }

    /** Mirrors GTNH CraftingCPUCluster: only a DualityInterface medium carrying the fake crafting card qualifies. */
    public boolean isFakeCraftingMode() {
        return medium instanceof appeng.helpers.DualityInterface
            && ((appeng.helpers.DualityInterface) medium).isFakeCraftingMode();
    }

    /** Copies one push may carry, at most {@link ECONativeBatchDispatch#MAX_COPIES}. */
    public long scaledProcessingCopyLimit(KeyCounter[] perCraftInputs) {
        return ECONativeBatchDispatch.copyLimit(perCraftInputs);
    }

    /** Successful native pushes drive the probe; AE2 additionally exposes unfinished outgoing transfers. */
    public boolean isScaledProcessingFullyInserted() {
        return ECONativeBatchDispatch.isFullyInserted(medium);
    }

    @Override
    public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputHolder) {
        IPatternDetails physical = pattern instanceof ECOProcessingExecutionPattern execution
            ? execution.providerLookupPattern()
            : pattern;
        if (!(physical instanceof NativePatternDetails) || !patterns.contains(physical)) return false;
        var nativePattern = nativePatternFor(physical);
        if (physical != pattern
            && (!supportsScaledProcessing() || !nativePattern.supportsPushInputsToExternalInventory())) return false;
        if (inputHolder.length != pattern.getInputs().length)
            throw new IllegalArgumentException("Source input dimensions differ from native pattern");
        long copies = pattern instanceof ECOProcessingExecutionPattern execution ? execution.copies() : 1L;
        MEInventoryCrafting table;
        if (pattern instanceof NativeCraftingPattern) {
            table = new MEInventoryCrafting(new ContainerNull(), 3, 3);
            KeyCounter[] copy = new KeyCounter[inputHolder.length];
            for (int i = 0; i < copy.length; i++) copy[i] = inputHolder[i].copy();
            ((NativeCraftingPattern) pattern).fillCraftingGrid(
                copy,
                (slot, stack) -> table.setInventorySlotContents(slot, appeng.util.item.AEItemStack.create(stack)));
            for (var counter : copy)
                if (!counter.isEmpty()) throw new IllegalArgumentException("Unexpected native crafting input surplus");
        } else {
            table = ECONativeBatchDispatch.processingTable(nativePattern, inputHolder, copies);
            if (table == null || !ECONativeBatchDispatch.applyAssemblerSize(table, copies)) return false;
        }
        boolean accepted = ECONativeBatchDispatch.push(medium, nativePattern.nativeDetails(), table);
        if (accepted) for (var counter : inputHolder) counter.clear();
        return accepted;
    }
}
