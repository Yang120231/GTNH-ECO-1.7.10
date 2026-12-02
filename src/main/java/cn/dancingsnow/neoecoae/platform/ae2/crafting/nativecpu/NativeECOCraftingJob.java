package cn.dancingsnow.neoecoae.platform.ae2.crafting.nativecpu;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import org.jetbrains.annotations.Nullable;

import appeng.api.config.CraftingMode;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingJob;
import appeng.api.networking.security.BaseActionSource;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IItemList;
import appeng.crafting.MECraftingInventory;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingServiceView;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingSubmitResult;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingPlan;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.confirm.ConfirmSubmitSource;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.GenericStack;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cn.dancingsnow.neoecoae.platform.jdk.JdkCompat;

/** Immutable native terminal facade; the original ECO plan and its execution contract remain intact. */
@SuppressWarnings({ "rawtypes", "unchecked" })
public final class NativeECOCraftingJob implements ICraftingJob {

    private final ICraftingPlan plan;
    private final IAEStack<?> output;
    private final MECraftingInventory snapshot;
    private final String error;
    private final Set<AEKey> extractionChecks;
    @Nullable
    private final KeyCounter publicationShortfall;
    private final net.minecraft.world.World world;
    private final appeng.api.networking.IGrid grid;
    private final cn.dancingsnow.neoecoae.platform.network.ServerTasks.Session session;
    private final CraftingServiceView catalog;
    private volatile Boolean nativeCpuSupport;
    /** A successful ECO rebind is not proof that a native CPU can use its original task keys. */
    private volatile long nativePublication, ecoPublication;

    NativeECOCraftingJob(ICraftingPlan plan, IAEStack<?> output, MECraftingInventory snapshot, String error,
        net.minecraft.world.World world, appeng.api.networking.IGrid grid,
        cn.dancingsnow.neoecoae.platform.network.ServerTasks.Session session, CraftingServiceView catalog,
        Set<AEKey> extractionChecks, @Nullable KeyCounter publicationShortfall) {
        this.world = world;
        this.grid = grid;
        this.session = session;
        this.catalog = catalog;
        this.nativePublication = this.ecoPublication = catalog.publication();
        this.plan = plan;
        this.output = output.copy();
        this.snapshot = snapshot;
        this.error = error;
        this.extractionChecks = extractionChecks.isEmpty() ? Collections.emptySet()
            : JdkCompat.setCopyOf(extractionChecks);
        this.publicationShortfall = publicationShortfall == null ? null : publicationShortfall.freeze();
    }

    /** Planned against this grid in the running server session, including CPUs in other loaded dimensions. */
    public boolean belongsToGrid(appeng.api.networking.IGrid grid) {
        if (this.grid != grid || !session.isRunning()) return false;
        return (ecoPublication = catalog.validatePlan(world, plan, false, ecoPublication)) >= 0;
    }

    public ICraftingPlan sourcePlan() {
        return plan;
    }

    /**
     * Submit-ready copy for the report's Shift force start: missing inputs become awaited items (1.21 force start).
     * A complete plan, or a failed planning attempt, is returned unchanged.
     */
    public NativeECOCraftingJob forced() {
        return forced(new KeyCounter());
    }

    /**
     * Force start that also accepts a stock shortfall found at submission: those inputs are awaited like missing
     * ones instead of failing the initial extraction. Unchanged when there is nothing to wait for.
     */
    public NativeECOCraftingJob forced(KeyCounter stockShortfall) {
        if (plan == null || !plan.simulation() && stockShortfall.isEmpty()) return this;
        return new NativeECOCraftingJob(
            new cn.dancingsnow.neoecoae.crafting.adapter.ae2.ECOForcedCraftingPlan(plan, stockShortfall),
            output,
            snapshot,
            error,
            world,
            grid,
            session,
            catalog,
            extractionChecks,
            publicationShortfall);
    }

    /**
     * The same confirmation request answered by a better plan the background search found for it; the output,
     * starting inventory and planning session stay those of this job.
     */
    public NativeECOCraftingJob improved(ICraftingPlan better) {
        if (plan == null || better == null
            || !better.finalOutput()
                .equals(plan.finalOutput()))
            throw new IllegalArgumentException("An improved plan must answer the same request");
        return new NativeECOCraftingJob(
            better,
            output,
            snapshot,
            error,
            world,
            grid,
            session,
            catalog,
            extractionChecks,
            publicationShortfall);
    }

    @Override
    public boolean isSimulation() {
        return plan == null || plan.simulation();
    }

    @Override
    public long getByteTotal() {
        return plan == null ? 0 : plan.bytes();
    }

    @Override
    public IAEStack getOutput() {
        return output.copy();
    }

    @Override
    public boolean simulateFor(int millis) {
        return false;
    }

    @Override
    public Future schedule() {
        return CompletableFuture.completedFuture(this);
    }

    /**
     * Whether a native AE2 CPU can run this plan unchanged: an ordinary ECO DAG made only of native patterns.
     * Cycle, exact-order and fuzzy-input plans still require the ECO runtime.
     */
    public boolean supportsNativeCpus() {
        Boolean supported = nativeCpuSupport;
        if (supported == null) {
            supported = plan != null
                && cn.dancingsnow.neoecoae.crafting.execution.ECOExternalCpuSupport.supportsPlan(plan);
            nativeCpuSupport = supported;
        }
        if (!supported || !session.isRunning()) return false;
        return (nativePublication = catalog.validatePlan(world, plan, true, nativePublication)) >= 0;
    }

    @Override
    public boolean supportsCPUCluster(ICraftingCPU cpu) {
        if (cpu instanceof NativeECOCpu) return true;
        return cpu instanceof appeng.me.cluster.implementations.CraftingCPUCluster && supportsNativeCpus();
    }

    @Override
    public CraftingMode getCraftingMode() {
        return plan instanceof cn.dancingsnow.neoecoae.crafting.adapter.ae2.ECOForcedCraftingPlan
            ? CraftingMode.IGNORE_MISSING
            : CraftingMode.STANDARD;
    }

    @Override
    public MECraftingInventory getStorageAtBeginning() {
        return snapshot;
    }

    public String getErrorMessage() {
        return error;
    }

    public Set<AEKey> extractionChecks() {
        return extractionChecks;
    }

    public @Nullable KeyCounter publicationShortfall() {
        return publicationShortfall;
    }

    /**
     * Native AE2 CPU fallback: stages the plan's task vector exactly like AE2's own jobs. ECO CPUs never reach
     * this path because their identity submits the original plan to the ECO runtime.
     */
    @Override
    public void startCrafting(MECraftingInventory storage, ICraftingCPU cpu, BaseActionSource source) {
        if (cpu instanceof NativeECOCpu) throw new IllegalStateException(
            "ECO execution contracts must be submitted through their native ECO CPU identity");
        if (!(cpu instanceof appeng.me.cluster.implementations.CraftingCPUCluster) || !supportsNativeCpus())
            // AE2 rolls back the staged CPU state for a branch failure, including its merge path.
            throw new appeng.crafting.CraftBranchFailure(output, output.getStackSize());
        var cluster = (appeng.me.cluster.implementations.CraftingCPUCluster) cpu;
        for (var task : plan.patternTimes()
            .entrySet())
            cluster.addCrafting(
                ((cn.dancingsnow.neoecoae.platform.ae2.crafting.NativePatternDetails) task.getKey()).nativeDetails(),
                task.getValue());
        for (var entry : plan.usedItems()) pull(storage, cluster, entry.getKey(), entry.getLongValue(), source);
        for (var entry : plan.emittedItems()) cluster.addEmitable(
            entry.getKey()
                .toNative(entry.getLongValue()));
    }

    private void pull(MECraftingInventory storage, appeng.me.cluster.implementations.CraftingCPUCluster cluster,
        AEKey key, long amount, BaseActionSource source) {
        IAEStack<?> stack = key.toNative(amount);
        long wanted = stack.getStackSize();
        if (wanted <= 0) return;
        IAEStack<?> extracted = storage.extractItems(stack.copy(), appeng.api.config.Actionable.MODULATE);
        long got = extracted == null ? 0 : extracted.getStackSize();
        if (got < wanted) {
            if (!cluster.isMissingMode()) {
                // AE2 catches this staging failure and returns only null. It has not committed the job.
                if (source instanceof ConfirmSubmitSource confirmation) confirmation
                    .record(plan, CraftingSubmitResult.missingIngredient(new GenericStack(key, wanted - got)));
                throw new appeng.crafting.CraftBranchFailure(stack, wanted);
            }
            cluster.addEmitable(
                stack.copy()
                    .setStackSize(wanted - got));
        }
        if (extracted != null && got > 0) cluster.addStorage(extracted);
    }

    @Override
    public void populatePlan(IItemList target) {
        if (plan == null) {
            target.add(output.copy());
            return;
        }
        for (var entry : plan.usedItems()) target.add(
            entry.getKey()
                .toNative(entry.getLongValue()));
        for (var entry : plan.missingItems()) target.add(
            entry.getKey()
                .toNative(entry.getLongValue()));
        for (var entry : plan.emittedItems()) {
            target.add(
                entry.getKey()
                    .toNative(entry.getLongValue()));
            target.addRequestable(
                entry.getKey()
                    .toNative(0)
                    .setCountRequestable(entry.getLongValue()));
        }
        KeyCounter crafting = new KeyCounter();
        for (var task : plan.patternTimes()
            .entrySet())
            for (var stack : task.getKey()
                .getOutputs())
                crafting.add(
                    stack.what(),
                    cn.dancingsnow.neoecoae.crafting.amount.NEMath.saturatingMultiply(stack.amount(), task.getValue()));
        for (var entry : crafting) target.addRequestable(
            entry.getKey()
                .toNative(0)
                .setCountRequestable(entry.getLongValue()));
    }
}
