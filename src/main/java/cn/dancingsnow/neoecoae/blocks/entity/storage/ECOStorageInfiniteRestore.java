package cn.dancingsnow.neoecoae.blocks.entity.storage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;

import org.jetbrains.annotations.Nullable;

import appeng.api.config.Actionable;
import cn.dancingsnow.neoecoae.api.capability.ECOFeature;
import cn.dancingsnow.neoecoae.api.storage.ECOStorageCells;
import cn.dancingsnow.neoecoae.api.storage.IECOStorageCell;
import cn.dancingsnow.neoecoae.api.storage.IECOStorageMigrationCell;
import cn.dancingsnow.neoecoae.crafting.amount.NEMath;
import cn.dancingsnow.neoecoae.impl.storage.infinite.ECOInfiniteStorageEngine;
import cn.dancingsnow.neoecoae.impl.storage.infinite.ECOInfiniteStorageMember;
import cn.dancingsnow.neoecoae.impl.storage.infinite.ECOInfiniteStorageTransfer;
import cn.dancingsnow.neoecoae.impl.storage.infinite.ECOStorageHostMode;
import cn.dancingsnow.neoecoae.impl.storage.infinite.HugeAmount;
import cn.dancingsnow.neoecoae.platform.ae2.grid.IActionSource;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cn.dancingsnow.neoecoae.platform.ae2.storage.IStorageProvider;
import cn.dancingsnow.neoecoae.platform.inventory.IItemHandlerModifiable;
import cn.dancingsnow.neoecoae.platform.minecraft.NativeWorldStorage;
import cn.dancingsnow.neoecoae.platform.minecraft.ServerWorldView;
import it.unimi.dsi.fastutil.objects.Object2LongMap;

/**
 * Plans and resumes durable restoration to normal cells, including safe component extraction.
 */
final class ECOStorageInfiniteRestore {

    private long extractionCheckTick = Long.MIN_VALUE;
    private String extractionCheckReason;
    private RestorePlan activeRestorePlan;
    private final java.util.ArrayDeque<AEKey> restoreQueue = new java.util.ArrayDeque<>();
    private long planGeneration;
    private long retryPreflightTick = Long.MIN_VALUE;
    private long retryTargetTick = Long.MIN_VALUE;
    private CompletableFuture<Boolean> restoreSealCheckpoint;
    private CompletableFuture<Boolean> targetCheckpoint;
    private final Map<AEKey, UUID> checkpointTransactions = new HashMap<>();
    private final java.util.Set<ECODriveBlockEntity> checkpointTargets = new java.util.HashSet<>();

    private final ECOStorageSystemBlockEntity host;

    ECOStorageInfiniteRestore(ECOStorageSystemBlockEntity host) {
        this.host = host;
    }

    boolean isRestoring() {
        return activeRestorePlan != null;
    }

    void invalidateExtractionCheck() {
        extractionCheckTick = Long.MIN_VALUE;
        retryPreflightTick = Long.MIN_VALUE;
    }

    IItemHandlerModifiable componentItemHandler(IItemHandlerModifiable delegate) {
        return new InfiniteComponentItemHandler(delegate);
    }

    void restoreInfiniteDomainToNormalStorageIfPossible() {
        long tick = host.getLevel()
            .getGameTime();
        if (activeRestorePlan == null && tick < retryPreflightTick) return;
        RestorePlan plan = createInfiniteRestorePlan();
        if (plan.canRestore()) {
            restoreInfiniteDomainToNormalStorage(plan);
        } else {
            retryPreflightTick = tick + 20;
            host.storageFaults()
                .report(
                    "restore",
                    plan.reason(),
                    host.getLevel()
                        .getGameTime());
        }
    }

    private RestorePlan createInfiniteRestorePlan() {
        if (activeRestorePlan != null) return activeRestorePlan;
        ECOInfiniteStorageEngine engine = host.getInfiniteEngine();
        if (engine == null) {
            return RestorePlan.blocked("missing infinite storage engine");
        }
        if (!engine.canExitOrRestore()) {
            return RestorePlan
                .blocked("infinite storage domain is " + engine.status() + " and cannot be restored to normal storage");
        }
        if (host.isFormedInfiniteMode() && !host.canReplaceInfiniteMembers()) {
            return RestorePlan.blocked("waiting for the previous infinite storage transfer to resume");
        }
        if (engine.isEmpty()) {
            return RestorePlan.allowed(cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.listOf());
        }
        if (host.getMissingInfiniteMembers() > 0)
            return RestorePlan.blocked("missing infinite member matrices; insert them again");
        if (host.getCluster() == null || host.infiniteDomainId() == null) {
            return RestorePlan.blocked("missing storage cluster or infinite domain");
        }
        List<RestoreTarget> targets = createRestoreTargets(host.infiniteDomainId());
        if (targets.isEmpty()) {
            return RestorePlan.blocked("no L9 storage matrices are available");
        }
        java.util.Set<UUID> targetIds = new java.util.HashSet<>();
        for (RestoreTarget target : targets) {
            if (!targetIds.add(target.identity)) return RestorePlan.blocked("duplicate restore target identity");
        }

        KeyCounter pending = new KeyCounter();
        engine.getRestoreStacks(pending);
        IActionSource source = IActionSource.ofMachine(host);
        for (Object2LongMap.Entry<AEKey> entry : pending) {
            AEKey key = entry.getKey();
            if (!targetIds.containsAll(engine.restoreTargetIds(key))) {
                return RestorePlan.blocked("an original restore target is missing; return its sealed matrix to resume");
            }
            HugeAmount amount = engine.getRestoreAmount(key);
            if (amount.compareTo(HugeAmount.of(Long.MAX_VALUE)) > 0) {
                return RestorePlan.blocked("domain contains stacks larger than a normal storage cell can hold");
            }
            var savedPlan = engine.restorePlan(key);
            if (!savedPlan.isEmpty()) {
                for (RestoreTarget target : targets) {
                    var goal = savedPlan.get(target.identity);
                    if (goal == null) continue;
                    long current = target.simulatedContents()
                        .get(key);
                    if (current < goal.before() || current > goal.after()) {
                        return RestorePlan.blocked("restore target contents differ from the saved transfer plan");
                    }
                    target.addSimulated(key, goal.after() - current);
                }
                continue;
            }
            long remaining = amount.toLongSaturated();
            for (RestoreTarget target : targets) {
                UUID transactionId = host.migrationTransactionId(
                    host.infiniteDomainId(),
                    target.drive(),
                    key,
                    amount.toLongSaturated(),
                    "from-domain");
                long alreadyRestored = Math.min(
                    remaining,
                    target.drive()
                        .getRestoreReceipt(transactionId));
                if (alreadyRestored > 0 && engine.restoreTransaction(key) == null) {
                    return RestorePlan.blocked("Legacy slot receipt cannot establish ownership of a restore key");
                }
                remaining -= alreadyRestored;
                if (remaining <= 0L) {
                    break;
                }
                long inserted = simulateInsertForRestore(target, key, remaining, source);
                if (inserted > 0L) {
                    target.addSimulated(key, inserted);
                }
                remaining -= inserted;
                if (remaining <= 0L) {
                    break;
                }
            }
            if (remaining > 0L) {
                return RestorePlan.blocked("normal storage matrices do not have enough compatible capacity");
            }
        }
        return RestorePlan.allowed(targets);
    }

    private List<RestoreTarget> createRestoreTargets(UUID domainId) {
        List<RestoreTarget> targets = new ArrayList<>();
        if (host.getCluster() == null) {
            return targets;
        }
        for (ECODriveBlockEntity drive : host.getCluster()
            .getDrives()) {
            ItemStack stack = drive.getCellStack();
            if (stack == null || cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.isEmpty(stack)) {
                continue;
            }
            if (!ECOInfiniteStorageMember.isMemberOf(stack, domainId) || !ECOInfiniteStorageMember.getIdentity(stack)
                .isPresent()) {
                continue;
            }
            ItemStack simulationStack = stack.copy();
            ECOInfiniteStorageMember.clearMember(simulationStack);
            IECOStorageCell simulatedCell = ECOStorageCells.getCellInventory(simulationStack, null);
            if (simulatedCell instanceof IECOStorageMigrationCell && simulatedCell.getTier()
                .supportsFeature(ECOFeature.INFINITE_STORAGE_CELL) && simulatedCell.isInfiniteStorageEligible()) {
                KeyCounter simulatedContents = new KeyCounter();
                simulatedCell.getAvailableStacks(simulatedContents);
                targets.add(new RestoreTarget(drive, simulatedCell, simulatedContents));
            }
        }
        return targets;
    }

    private long simulateInsertForRestore(RestoreTarget target, AEKey key, long amount, IActionSource source) {
        IECOStorageCell cell = target.simulatedCell();
        if (cell instanceof IECOStorageMigrationCell migrationCell) {
            return migrationCell.simulateInsertForMigration(
                key,
                amount,
                target.simulatedContents(),
                target.simulatedTypes,
                target.simulatedAmount);
        }
        // Unknown handlers must still be probed without mutation. Such handlers are allowed to return a conservative
        // capacity; the real restore below remains authoritative and verifies the final aggregate.
        return insertForRestore(cell, key, amount, Actionable.SIMULATE, source);
    }

    private void restoreInfiniteDomainToNormalStorage(RestorePlan plan) {
        if (!(host.getLevel() instanceof ServerWorldView serverLevel)) {
            return;
        }
        ECOInfiniteStorageEngine engine = host.getInfiniteEngine();
        if (engine == null || engine.isEmpty()) {
            host.exitInfiniteModeIfSafe();
            return;
        }
        if (host.infiniteDomainId() == null) {
            return;
        }
        if (!engine.canExitOrRestore()) return;
        java.util.Set<UUID> targetIds = new java.util.HashSet<>();
        for (RestoreTarget target : plan.targets()) {
            ECODriveBlockEntity drive = target.drive();
            if (drive.isRemoved() || host.getCluster() == null
                || !host.getCluster()
                    .getDrives()
                    .contains(drive)
                || serverLevel.getBlockEntity(drive.getBlockPos()) != drive
                || !ECOInfiniteStorageMember.isMemberOf(drive.getCellStack(), host.infiniteDomainId())
                || !target.identity.equals(ECOInfiniteStorageMember.identity(drive.getCellStack()))
                || !targetIds.add(target.identity)) {
                activeRestorePlan = null;
                restoreSealCheckpoint = null;
                targetCheckpoint = null;
                checkpointTransactions.clear();
                checkpointTargets.clear();
                host.refreshInfiniteStorageAccess();
                restoreQueue.clear();
                host.storageFaults()
                    .report(
                        "restore",
                        "Restore target changed; waiting for original sealed matrices",
                        host.getLevel()
                            .getGameTime());
                return;
            }
        }
        if (activeRestorePlan == null) {
            if (host.getLevel()
                .getGameTime() < retryTargetTick) return;
            var fields = new HashMap<TileEntity, List<String>>();
            for (RestoreTarget target : plan.targets()) {
                var drive = target.drive();
                ((IECOStorageMigrationCell) drive.getCellInventory())
                    .persistMigrationContents(serverLevel.nativeWorld());
                drive.setChanged();
                fields.put(drive, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.listOf("neoecoae_fields"));
            }
            host.setChanged();
            fields.put(
                host,
                cn.dancingsnow.neoecoae.platform.jdk.JdkCompat
                    .listOf("infiniteDomainId", "infiniteHostMode", "infiniteMemberIds"));
            restoreSealCheckpoint = NativeWorldStorage.checkpointTiles(serverLevel.nativeWorld(), fields);
            activeRestorePlan = plan;
            host.refreshInfiniteStorageAccess();
        }
        if (restoreSealCheckpoint != null) {
            if (!restoreSealCheckpoint.isDone()) return;
            if (!restoreSealCheckpoint.getNow(false)) {
                restoreSealCheckpoint = null;
                activeRestorePlan = null;
                retryTargetTick = host.getLevel()
                    .getGameTime() + 20;
                host.storageFaults()
                    .report(
                        "restore",
                        "Restore target seals not saved",
                        host.getLevel()
                            .getGameTime());
                return;
            }
            KeyCounter pending = new KeyCounter();
            engine.getRestoreStacks(pending);
            Map<AEKey, UUID> transactions = new HashMap<>();
            Map<AEKey, Map<UUID, ECOInfiniteStorageEngine.RestoreTargetAmounts>> goals = new HashMap<>();
            for (var entry : pending) {
                AEKey key = entry.getKey();
                UUID transaction = engine.restoreTransaction(key);
                transactions.put(key, transaction == null ? UUID.randomUUID() : transaction);
                var savedPlan = engine.restorePlan(key);
                if (!savedPlan.isEmpty()) {
                    goals.put(key, savedPlan);
                    continue;
                }
                Map<UUID, ECOInfiniteStorageEngine.RestoreTargetAmounts> amounts = new HashMap<>();
                for (RestoreTarget target : plan.targets()) {
                    var cell = (IECOStorageMigrationCell) target.drive()
                        .getCellInventory();
                    long before = cell.getMigrationAmount(key);
                    long after = target.simulatedContents()
                        .get(key);
                    UUID oldReceipt = host.migrationTransactionId(
                        host.infiniteDomainId(),
                        target.drive(),
                        key,
                        entry.getLongValue(),
                        "from-domain");
                    long transferred = Math.addExact(
                        target.drive()
                            .getRestoreReceipt(oldReceipt),
                        after - before);
                    amounts.put(
                        target.identity,
                        new ECOInfiniteStorageEngine.RestoreTargetAmounts(before, after, transferred));
                }
                goals.put(key, amounts);
            }
            // Freeze all source keys before any target changes. The durable target quantities also make a crash
            // between an external cell's SavedData write and its chunk receipt recoverable without reinsertion.
            if (!engine.reserveRestores(transactions, targetIds, goals)) return;
            restoreSealCheckpoint = null;
            planGeneration = engine.requestCheckpoint();
            restoreQueue.clear();
            for (var entry : pending) restoreQueue.addLast(entry.getKey());
            IStorageProvider.requestUpdate(host.getNetworkNode());
        }
        if (!engine.isCheckpointSaved(planGeneration)) return;
        if (host.getLevel()
            .getGameTime() < retryTargetTick) return;
        IActionSource source = IActionSource.ofMachine(host);
        for (int count = 0; count < ECOInfiniteStorageTransfer.KEYS_PER_TICK && !restoreQueue.isEmpty(); count++) {
            AEKey key = restoreQueue.peekFirst();
            if (engine.getRestoreAmount(key)
                .isZero()) {
                restoreQueue.removeFirst();
                continue;
            }
            var goals = engine.restorePlan(key);
            for (RestoreTarget target : plan.targets()) {
                var goal = goals.get(target.identity);
                if (goal == null || goal.transferred() == 0) continue;
                var cell = (IECOStorageMigrationCell) target.drive()
                    .getCellInventory();
                if (!ECOInfiniteStorageTransfer.restoreTarget(cell, key, goal, source)) {
                    retryTargetTick = host.getLevel()
                        .getGameTime() + 20;
                    host.storageFaults()
                        .report(
                            "restore",
                            "Waiting for compatible target capacity",
                            host.getLevel()
                                .getGameTime());
                    return;
                }
                checkpointTargets.add(target.drive());
            }
            checkpointTransactions.put(key, engine.restoreTransaction(key));
            restoreQueue.removeFirst();
        }
        if (!restoreQueue.isEmpty()) return;
        if (!checkpointTransactions.isEmpty()) {
            if (targetCheckpoint == null) {
                var fields = new HashMap<TileEntity, List<String>>();
                for (var drive : checkpointTargets) {
                    ((IECOStorageMigrationCell) drive.getCellInventory())
                        .persistMigrationContents(serverLevel.nativeWorld());
                    drive.setChanged();
                    fields.put(drive, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.listOf("neoecoae_fields"));
                }
                targetCheckpoint = NativeWorldStorage.checkpointTiles(serverLevel.nativeWorld(), fields);
                return;
            }
            if (!targetCheckpoint.isDone()) return;
            if (!targetCheckpoint.getNow(false)) {
                targetCheckpoint = null;
                retryTargetTick = host.getLevel()
                    .getGameTime() + 20;
                host.storageFaults()
                    .report(
                        "restore",
                        "Target chunk save not confirmed",
                        host.getLevel()
                            .getGameTime());
                return;
            }
            Map<AEKey, UUID> completed = new HashMap<>();
            for (var entry : checkpointTransactions.entrySet()) {
                completed.put(entry.getKey(), entry.getValue());
                if (completed.size() >= ECOInfiniteStorageTransfer.KEYS_PER_TICK) break;
            }
            if (!engine.finishRestores(completed)) return;
            checkpointTransactions.keySet()
                .removeAll(completed.keySet());
            if (!checkpointTransactions.isEmpty()) return;
        }
        checkpointTargets.clear();
        targetCheckpoint = null;
        activeRestorePlan = null;
        host.refreshInfiniteStorageAccess();
        host.exitInfiniteModeIfSafe();
    }

    private long insertForRestore(IECOStorageCell cell, AEKey key, long amount, Actionable mode, IActionSource source) {
        if (cell instanceof IECOStorageMigrationCell migrationCell) {
            return migrationCell.insertForMigration(key, amount, mode, source);
        }
        return cell.insert(key, amount, mode, source);
    }

    @Nullable
    public String blockedInfiniteComponentExtractionReason() {
        ItemStack stack = host.infiniteComponentInventory()
            .getStackInSlot(0);
        if (!host.hasRequiredInfiniteComponents(stack) || !host.storageHostMode()
            .isInfiniteState()) {
            return null;
        }
        if (host.storageHostMode() == ECOStorageHostMode.MIGRATING_TO_INFINITE) {
            return "infinite storage migration is still in progress";
        }
        long tick = host.getLevel() == null ? 0L
            : host.getLevel()
                .getGameTime();
        if (extractionCheckTick == Long.MIN_VALUE || tick - extractionCheckTick >= 20L) {
            extractionCheckTick = tick;
            RestorePlan plan = createInfiniteRestorePlan();
            extractionCheckReason = plan.canRestore() ? null : plan.reason();
        }
        return extractionCheckReason;
    }

    private static final class RestoreTarget {

        private final ECODriveBlockEntity drive;
        private final IECOStorageCell simulatedCell;
        private final KeyCounter simulatedContents;
        private final UUID identity;
        private long simulatedTypes;
        private long simulatedAmount;

        private RestoreTarget(ECODriveBlockEntity drive, IECOStorageCell cell, KeyCounter contents) {
            this.drive = drive;
            this.simulatedCell = cell;
            this.simulatedContents = contents;
            this.identity = ECOInfiniteStorageMember.getIdentity(drive.getCellStack())
                .orElseThrow(IllegalStateException::new);
            for (var entry : contents) {
                if (entry.getLongValue() > 0L) {
                    simulatedTypes++;
                    simulatedAmount = NEMath.saturatingAdd(simulatedAmount, entry.getLongValue());
                }
            }
        }

        private ECODriveBlockEntity drive() {
            return drive;
        }

        private IECOStorageCell simulatedCell() {
            return simulatedCell;
        }

        private KeyCounter simulatedContents() {
            return simulatedContents;
        }

        private void addSimulated(AEKey key, long amount) {
            if (amount <= 0L) return;
            if (simulatedContents.get(key) == 0L) simulatedTypes++;
            simulatedAmount = NEMath.saturatingAdd(simulatedAmount, amount);
            simulatedContents.add(key, amount);
        }
    }

    @com.github.bsideup.jabel.Desugar
    private record RestorePlan(boolean canRestore, List<RestoreTarget> targets, String reason) {

        private static RestorePlan allowed(List<RestoreTarget> targets) {
            return new RestorePlan(true, targets, "");
        }

        private static RestorePlan blocked(String reason) {
            return new RestorePlan(false, cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.listOf(), reason);
        }
    }

    private final class InfiniteComponentItemHandler implements IItemHandlerModifiable {

        private final IItemHandlerModifiable delegate;

        private InfiniteComponentItemHandler(IItemHandlerModifiable delegate) {
            this.delegate = delegate;
        }

        @Override
        public int getSlots() {
            return delegate.getSlots();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            ItemStack stack = delegate.getStackInSlot(slot);
            if (cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.isEmpty(stack)) {
                return null;
            }
            // The component's serialized data can be very large. The UI only needs the item
            // identity/icon; sending its full tag through the open-screen advanced packet can
            // overflow LDLib's fixed buffer. Keep the authoritative stack in the delegate.
            return new ItemStack(stack.getItem(), cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.count(stack));
        }

        @Override
        public void setStackInSlot(int slot, ItemStack stack) {
            if (slot != 0 || (!cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.isEmpty(stack)
                && !ECOStorageSystemBlockEntity.isInfiniteComponent(stack))) {
                return;
            }
            ItemStack current = delegate.getStackInSlot(slot);
            if (host.storageHostMode() == ECOStorageHostMode.MIGRATING_TO_INFINITE
                && host.hasRequiredInfiniteComponents(current)
                && !host.hasRequiredInfiniteComponents(stack)) {
                return;
            }
            // ItemHandlerSlot.getMaxStackSize() temporarily clears and restores the slot while
            // simulating a quick-move insertion. This setter must therefore remain side-effect-free;
            // the host checks the final component count on its tick for quick-move removals.
            delegate.setStackInSlot(slot, stack);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (slot != 0 || cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.isEmpty(stack)
                || !ECOStorageSystemBlockEntity.isInfiniteComponent(stack)) {
                return stack;
            }
            return delegate.insertItem(slot, stack, simulate);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            if (slot != 0 || amount <= 0) {
                return null;
            }
            ItemStack stack = delegate.getStackInSlot(slot);
            if (cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.isEmpty(stack)) {
                return null;
            }
            if (!host.storageHostMode()
                .isInfiniteState() || !host.hasRequiredInfiniteComponents(stack)) {
                return delegate.extractItem(slot, amount, simulate);
            }

            if (host.storageHostMode() == ECOStorageHostMode.MIGRATING_TO_INFINITE) {
                return null;
            }

            RestorePlan plan = createInfiniteRestorePlan();
            if (!plan.canRestore()) {
                return null;
            }
            if (!simulate) {
                host.requestInfiniteExit();
                host.setChanged();
                restoreInfiniteDomainToNormalStorage(plan);
                if (host.storageHostMode()
                    .isInfiniteState()) {
                    return null;
                }
            }
            return delegate.extractItem(slot, amount, simulate);
        }

        @Override
        public int getSlotLimit(int slot) {
            return delegate.getSlotLimit(slot);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return slot == 0 && ECOStorageSystemBlockEntity.isInfiniteComponent(stack)
                && delegate.isItemValid(slot, stack);
        }
    }
}
