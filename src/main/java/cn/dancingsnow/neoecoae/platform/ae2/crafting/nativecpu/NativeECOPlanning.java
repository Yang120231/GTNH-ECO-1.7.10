package cn.dancingsnow.neoecoae.platform.ae2.crafting.nativecpu;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import net.minecraft.world.World;

import org.jetbrains.annotations.Nullable;

import appeng.api.config.Actionable;
import appeng.api.config.CraftingMode;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingCallback;
import appeng.api.networking.crafting.ICraftingJob;
import appeng.api.networking.security.BaseActionSource;
import appeng.api.storage.data.IAEStack;
import appeng.crafting.MECraftingInventory;
import appeng.crafting.v2.CraftingJobV2;
import cn.dancingsnow.neoecoae.api.me.planning.ECOPlannerOptions;
import cn.dancingsnow.neoecoae.blocks.entity.ECOMachineInterfaceBlockEntity;
import cn.dancingsnow.neoecoae.blocks.entity.computation.ECOComputationSystemBlockEntity;
import cn.dancingsnow.neoecoae.crafting.planner.ECOPlannerInventory;
import cn.dancingsnow.neoecoae.crafting.planner.ECOPlanningService;
import cn.dancingsnow.neoecoae.multiblock.cluster.NEComputationCluster;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CalculationStrategy;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingCpuHelper;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingServiceView;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingPlan;
import cn.dancingsnow.neoecoae.platform.ae2.grid.GridView;
import cn.dancingsnow.neoecoae.platform.ae2.grid.IActionSource;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.GenericStack;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cn.dancingsnow.neoecoae.platform.network.ServerTasks;
import cn.dancingsnow.neoecoae.platform.network.ServerThread;

/** Native terminal entry and callback lifecycle for the real source planning service. */
@SuppressWarnings({ "rawtypes", "unchecked" })
public final class NativeECOPlanning {

    private static final int MAX_CATALOG_RETRIES = 8;
    private static final int MAX_STOCK_REPLANS = 3;
    private static final Set<Pending> PENDING = Collections.newSetFromMap(new IdentityHashMap<>());

    private NativeECOPlanning() {}

    public static List<ECOComputationSystemBlockEntity> hosts(IGrid grid) {
        List<ECOComputationSystemBlockEntity> hosts = allHosts(grid);
        hosts.removeIf(
            host -> host.getCluster() == null || !host.getCluster()
                .isActive());
        hosts.sort(
            Comparator.comparingInt(
                (ECOComputationSystemBlockEntity host) -> host.getBlockPos()
                    .getX())
                .thenComparingInt(
                    host -> host.getBlockPos()
                        .getY())
                .thenComparingInt(
                    host -> host.getBlockPos()
                        .getZ()));
        return hosts;
    }

    /**
     * Every computation host attached to the grid, including unformed or unpowered ones. Grid-wide planner settings
     * are written to all of them so a host that comes back online cannot reintroduce a stale value.
     */
    public static List<ECOComputationSystemBlockEntity> allHosts(IGrid grid) {
        List<ECOComputationSystemBlockEntity> hosts = new ArrayList<>();
        if (grid == null) return hosts;
        for (Class<? extends IGridHost> type : grid.getMachinesClasses()) {
            if (!ECOComputationSystemBlockEntity.class.isAssignableFrom(type)
                && !ECOMachineInterfaceBlockEntity.class.isAssignableFrom(type)) continue;
            for (IGridNode node : grid.getMachines(type)) {
                if (node.getMachine() instanceof ECOComputationSystemBlockEntity host) hosts.add(host);
                else if (node.getMachine() instanceof ECOMachineInterfaceBlockEntity<?>port
                    && port.getCluster() instanceof NEComputationCluster cluster
                    && !cluster.isDestroyed()
                    && cluster.usesCompactGrid()
                    && cluster.getNode() == node) hosts.add(cluster.getController());
            }
        }
        return hosts;
    }

    public static ECOComputationSystemBlockEntity settings(IGrid grid, IActionSource source) {
        return selectHost(grid, source, false);
    }

    public static @Nullable ECOComputationSystemBlockEntity fastPlannerHost(IGrid grid, IActionSource source) {
        return selectHost(grid, source, true);
    }

    private static @Nullable ECOComputationSystemBlockEntity selectHost(IGrid grid, IActionSource source,
        boolean fastPlannerOnly) {
        List<ECOComputationSystemBlockEntity> hosts = hosts(grid);
        hosts.removeIf(
            host -> fastPlannerOnly && !host.isFastPlannerEnabled() || source != null && !host.getCluster()
                .canBeAutoSelectedFor(source));
        if (source != null) hosts.sort(
            Comparator.comparing(
                (ECOComputationSystemBlockEntity host) -> !host.getCluster()
                    .isPreferredFor(source)));
        return hosts.isEmpty() ? null : hosts.get(0);
    }

    /** Whether a confirmation container's planning future was produced by this ECO route. */
    public static boolean isEcoPlanning(Future<?> future) {
        return future instanceof Pending;
    }

    /** Every ingredient keeps the same native-semantics routing check as an individual request. */
    public static boolean supportsOrder(IGrid grid, List<GenericStack> ingredients, ECOPlannerOptions options) {
        for (var ingredient : ingredients) {
            var output = ingredient.what()
                .toNative(ingredient.amount());
            if (NativePlannerRouting.routeToNative(grid, output, options.ignorePatternSubstitutions())) return false;
        }
        return true;
    }

    public static void prewarm(World world, IGrid grid, BaseActionSource source, IAEStack<?> output) {
        if (world == null || world.isRemote || grid == null || source == null || output == null) return;
        var host = fastPlannerHost(grid, IActionSource.of(source));
        if (host == null) return;
        var key = AEKey.fromNative(output);
        var options = ECOPlannerOptions.from(host);
        if (key == null || NativePlannerRouting.routeToNative(grid, output, options.ignorePatternSubstitutions()))
            return;
        ECOPlanningService.prewarm(
            GridView.of(grid)
                .captureCraftingService(world),
            key,
            options);
    }

    public static Future<ICraftingJob> begin(World world, IGrid grid, BaseActionSource source, IAEStack<?> output,
        ICraftingCallback callback) {
        return begin(world, grid, source, output, callback, Collections.emptySet());
    }

    public static Future<ICraftingJob> begin(World world, IGrid grid, BaseActionSource source, IAEStack<?> output,
        ICraftingCallback callback, Set<AEKey> extractionChecks) {
        if (world == null || world.isRemote
            || grid == null
            || source == null
            || output == null
            || output.getStackSize() <= 0) return null;
        var key = AEKey.fromNative(output);
        if (key == null) return null;
        var action = IActionSource.of(source);
        var host = fastPlannerHost(grid, action);
        if (host == null) return null;
        ServerTasks.assertServerThread();
        var options = ECOPlannerOptions.from(host);
        var checks = new LinkedHashSet<>(extractionChecks);
        Attempt attempt = startAttempt(world, grid, source, output, key, options, action, checks);
        Pending pending = new Pending(
            world,
            grid,
            source,
            action,
            output,
            key,
            attempt,
            checks,
            callback,
            ServerTasks.captureSession());
        PENDING.add(pending);
        return pending;
    }

    private static Attempt startAttempt(World world, IGrid grid, BaseActionSource source, IAEStack<?> output, AEKey key,
        ECOPlannerOptions options, IActionSource action, Set<AEKey> extractionChecks) {
        return NativePlannerRouting.routeToNative(grid, output, options.ignorePatternSubstitutions())
            ? startNativeAttempt(world, grid, source, output)
            : startEcoAttempt(world, grid, key, output.getStackSize(), options, action, extractionChecks);
    }

    private static Attempt startNativeAttempt(World world, IGrid grid, BaseActionSource source, IAEStack<?> output) {
        var catalog = GridView.of(grid)
            .captureCraftingService(world);
        Future<ICraftingJob> fallback = new CraftingJobV2(world, grid, source, output, CraftingMode.STANDARD, null)
            .schedule();
        return new Attempt(null, new MECraftingInventory(), catalog, fallback, ServerThread.tick());
    }

    private static Attempt startEcoAttempt(World world, IGrid grid, AEKey key, long amount, ECOPlannerOptions options,
        IActionSource action, Set<AEKey> extractionChecks) {
        var view = GridView.of(grid);
        var catalog = view.captureCraftingService(world);
        var inventory = ECOPlannerInventory.capture(view, action, extractionChecks);
        MECraftingInventory snapshot = new MECraftingInventory();
        for (var entry : inventory.toKeyCounter()) snapshot.injectItems(
            entry.getKey()
                .toNative(entry.getLongValue()),
            Actionable.MODULATE);
        var future = ECOPlanningService
            .begin(catalog, inventory, key, amount, CalculationStrategy.REPORT_MISSING_ITEMS, options);
        return new Attempt(future, snapshot, catalog, null, ServerThread.tick());
    }

    public static void tick() {
        ECOPlanningService.expirePreview(false);
        for (Pending pending : new ArrayList<>(PENDING)) {
            if (!pending.session.isRunning() || !pending.isWorldLoaded()) {
                pending.cancel(true);
                PENDING.remove(pending);
                continue;
            }
            if (!pending.publishIfReady()) continue;
            PENDING.remove(pending);
            if (pending.isCancelled() || pending.callback == null) continue;
            try {
                pending.callback.calculationComplete(pending.get());
            } catch (InterruptedException interrupted) {
                Thread.currentThread()
                    .interrupt();
            } catch (ExecutionException failed) {
                pending.callback.calculationComplete(pending.failedJob(String.valueOf(failed.getCause())));
            }
        }
    }

    public static void unload(World world) {
        ECOPlanningService.expirePreview(true);
        for (Pending pending : new ArrayList<>(PENDING)) if (pending.world == world) {
            pending.cancel(true);
            PENDING.remove(pending);
        }
    }

    public static void clear() {
        ECOPlanningService.expirePreview(true);
        for (Pending pending : new ArrayList<>(PENDING)) pending.cancel(true);
        PENDING.clear();
    }

    private static final class Attempt {

        final Future<ICraftingPlan> ecoFuture;
        final MECraftingInventory snapshot;
        final CraftingServiceView catalog;
        final Future<ICraftingJob> nativeFallback;
        final long startedTick;

        Attempt(Future<ICraftingPlan> ecoFuture, MECraftingInventory snapshot, CraftingServiceView catalog,
            Future<ICraftingJob> nativeFallback, long startedTick) {
            this.ecoFuture = ecoFuture;
            this.snapshot = snapshot;
            this.catalog = catalog;
            this.nativeFallback = nativeFallback;
            this.startedTick = startedTick;
        }

        boolean isDone() {
            return nativeFallback != null ? nativeFallback.isDone() : ecoFuture.isDone();
        }

        void cancel(boolean interrupt) {
            if (nativeFallback != null) nativeFallback.cancel(interrupt);
            else ecoFuture.cancel(interrupt);
        }
    }

    private static final class Pending implements Future<ICraftingJob> {

        final World world;
        final IGrid grid;
        final BaseActionSource actionSource;
        final IActionSource action;
        final IAEStack<?> output;
        final AEKey key;
        final Set<AEKey> extractionChecks;
        final ICraftingCallback callback;
        final ServerTasks.Session session;
        private Attempt attempt;
        private int catalogRetries;
        private int stockReplans;
        /** Completing a worker attempt is not completing the job: only the server can validate and publish it. */
        private final CompletableFuture<ICraftingJob> result = new CompletableFuture<>();

        Pending(World world, IGrid grid, BaseActionSource actionSource, IActionSource action, IAEStack<?> output,
            AEKey key, Attempt attempt, Set<AEKey> extractionChecks, ICraftingCallback callback,
            ServerTasks.Session session) {
            this.world = world;
            this.grid = grid;
            this.actionSource = actionSource;
            this.action = action;
            this.output = output.copy();
            this.key = key;
            this.attempt = attempt;
            this.extractionChecks = extractionChecks;
            this.callback = callback;
            this.session = session;
        }

        private NativeECOCraftingJob failedJob(String message) {
            return failedJob(message, null);
        }

        private NativeECOCraftingJob failedJob(String message, @Nullable KeyCounter shortfall) {
            return new NativeECOCraftingJob(
                null,
                output,
                attempt.snapshot,
                message,
                world,
                grid,
                session,
                attempt.catalog,
                extractionChecks,
                shortfall);
        }

        boolean isWorldLoaded() {
            return net.minecraftforge.common.DimensionManager.getWorld(world.provider.dimensionId) == world;
        }

        private void retryCatalogOnServerThread() {
            catalogRetries++;
            var host = fastPlannerHost(grid, action);
            if (host == null && catalogRetries < MAX_CATALOG_RETRIES) {
                // The computation cluster may be reforming; revisit this completed attempt on a later tick.
                attempt = new Attempt(attempt.ecoFuture, attempt.snapshot, attempt.catalog, null, ServerThread.tick());
                return;
            }
            restartOnServerThread(host);
        }

        private void restartOnServerThread(@Nullable ECOComputationSystemBlockEntity host) {
            attempt.cancel(true);
            attempt = host == null ? startNativeAttempt(world, grid, actionSource, output)
                : startAttempt(
                    world,
                    grid,
                    actionSource,
                    output,
                    key,
                    ECOPlannerOptions.from(host),
                    action,
                    extractionChecks);
        }

        private boolean publishIfReady() {
            if (!result.isDone() && attempt.isDone()) {
                try {
                    resolveOnServer(true);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread()
                        .interrupt();
                }
            }
            return result.isDone();
        }

        private void resolveOnServer(boolean retryCatalog) throws InterruptedException {
            try {
                resolveOnServer(retryCatalog, 0L, null);
            } catch (TimeoutException impossible) {
                throw new IllegalStateException("Untimed get threw TimeoutException", impossible);
            }
        }

        private void resolveOnServer(boolean retryCatalog, long timeout, @Nullable TimeUnit unit)
            throws InterruptedException, TimeoutException {
            boolean timed = unit != null;
            long deadline = timed ? System.nanoTime() + Math.max(0L, unit.toNanos(timeout)) : 0L;
            do {
                long remainingNanos = timed ? Math.max(0L, deadline - System.nanoTime()) : 0L;
                resolveAttemptOnServer(retryCatalog, timed, remainingNanos);
            } while (!retryCatalog && !result.isDone());
        }

        private void resolveAttemptOnServer(boolean retryCatalog, boolean timed, long remainingNanos)
            throws InterruptedException, TimeoutException {
            if (!session.isRunning() || !isWorldLoaded()) {
                cancel(true);
                return;
            }
            Attempt current = attempt;
            try {
                // Do not hold the request lock while waiting: cancel() must be able to interrupt the worker.
                if (current.nativeFallback != null) {
                    result.complete(
                        timed ? current.nativeFallback.get(
                            Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remainingNanos)),
                            TimeUnit.MILLISECONDS) : current.nativeFallback.get());
                    return;
                }
                ICraftingPlan plan = timed ? current.ecoFuture.get(remainingNanos, TimeUnit.NANOSECONDS)
                    : current.ecoFuture.get();
                synchronized (this) {
                    if (result.isDone()) return;
                    if (plan == null) {
                        result.complete(failedJob("ECO planning ended without a plan"));
                    } else if (current.catalog.validatePlan(world, plan, false) < 0) {
                        if (retryCatalog && catalogRetries < MAX_CATALOG_RETRIES) {
                            if (ServerThread.tick() != current.startedTick) retryCatalogOnServerThread();
                        } else {
                            result.complete(
                                failedJob("Crafting network or recipes changed during planning; retry the request"));
                        }
                    } else if (plan.simulation() || plan.usedItems()
                        .isEmpty() || validateStockOnServer(plan)) {
                            var plannedOutput = plan.finalOutput();
                            result.complete(
                                new NativeECOCraftingJob(
                                    plan,
                                    plannedOutput.what()
                                        .toNative(plannedOutput.amount()),
                                    current.snapshot,
                                    "",
                                    world,
                                    grid,
                                    session,
                                    current.catalog,
                                    extractionChecks,
                                    null));
                        }
                }
            } catch (CancellationException cancelled) {
                result.cancel(false);
            } catch (ExecutionException failed) {
                result.completeExceptionally(failed.getCause());
            } catch (RuntimeException | LinkageError unavailable) {
                result.complete(failedJob(String.valueOf(unavailable)));
            }
        }

        private boolean validateStockOnServer(ICraftingPlan plan) {
            var shortfall = CraftingCpuHelper.initialShortfall(plan, GridView.of(grid), action);
            if (shortfall.isEmpty()) return true;
            extractionChecks.addAll(shortfall.keySet());
            if (stockReplans < MAX_STOCK_REPLANS) {
                stockReplans++;
                restartOnServerThread(fastPlannerHost(grid, action));
            } else {
                result.complete(failedJob("Required stock is still unavailable after automatic replanning", shortfall));
            }
            return false;
        }

        @Override
        public synchronized boolean cancel(boolean interrupt) {
            if (result.isDone() || !result.cancel(false)) return false;
            attempt.cancel(interrupt);
            return true;
        }

        @Override
        public boolean isCancelled() {
            return result.isCancelled();
        }

        @Override
        public boolean isDone() {
            return result.isDone();
        }

        @Override
        public ICraftingJob get() throws InterruptedException, ExecutionException {
            // Early synchronous reads on the server may wait for the worker, never for the next server tick.
            if (!result.isDone() && ServerTasks.isServerThread()) resolveOnServer(false);
            return result.get();
        }

        @Override
        public ICraftingJob get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
            java.util.Objects.requireNonNull(unit);
            if (!result.isDone() && ServerTasks.isServerThread()) resolveOnServer(false, timeout, unit);
            return result.get(timeout, unit);
        }
    }
}
