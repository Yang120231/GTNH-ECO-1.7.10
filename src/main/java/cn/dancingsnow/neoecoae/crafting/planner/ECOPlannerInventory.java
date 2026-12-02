package cn.dancingsnow.neoecoae.crafting.planner;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;

import appeng.api.config.Actionable;
import appeng.api.implementations.tiles.IChestOrDrive;
import appeng.items.storage.ItemCreativeStorageCell;
import cn.dancingsnow.neoecoae.blocks.entity.storage.ECODriveBlockEntity;
import cn.dancingsnow.neoecoae.crafting.amount.PlannerAmount;
import cn.dancingsnow.neoecoae.crafting.display.terminal.ExactAmountSource;
import cn.dancingsnow.neoecoae.crafting.planner.solve.PlannerInventorySnapshot;
import cn.dancingsnow.neoecoae.grid.NEMachineLookup;
import cn.dancingsnow.neoecoae.impl.storage.ECOCreativeCell;
import cn.dancingsnow.neoecoae.platform.ae2.grid.GridView;
import cn.dancingsnow.neoecoae.platform.ae2.grid.IActionSource;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.storage.StorageCell;

/** Captured on the server thread, preserving unlimited-source identity alongside AE2's long counter. */
public final class ECOPlannerInventory {

    private ECOPlannerInventory() {}

    public static PlannerInventorySnapshot capture(GridView grid) {
        return capture(grid, IActionSource.empty(), Collections.emptySet());
    }

    public static PlannerInventorySnapshot capture(GridView grid, IActionSource source, Set<AEKey> extractionChecks) {
        var storage = grid.getStorageService();
        var inventory = storage.getCachedInventory();
        Set<AEKey> unbounded = collectUnboundedKeys(grid);
        var amounts = new LinkedHashMap<AEKey, PlannerAmount>();
        for (var entry : inventory)
            if (entry.getLongValue() > 0) amounts.put(entry.getKey(), PlannerAmount.of(entry.getLongValue()));
        storage.getExactAmounts()
            .forEach((key, amount) -> {
                if (amount.infinite()) {
                    amounts.remove(key);
                    unbounded.add(key);
                } else amounts.put(key, PlannerAmount.of(amount.value()));
            });
        for (AEKey key : extractionChecks) {
            long wanted = unbounded.contains(key) ? Long.MAX_VALUE
                : amounts.getOrDefault(key, PlannerAmount.ZERO)
                    .min(PlannerAmount.of(Long.MAX_VALUE))
                    .longValueExact();
            if (wanted <= 0) continue;
            long extracted = storage.getInventory()
                .extract(key, wanted, Actionable.SIMULATE, source);
            if (extracted < wanted) {
                unbounded.remove(key);
                amounts.put(key, PlannerAmount.of(Math.max(0L, extracted)));
            }
        }
        return PlannerInventorySnapshot.exact(amounts, unbounded);
    }

    /**
     * Returns keys supplied by an unbounded storage source in this grid. The ordinary AE2
     * aggregate only exposes a saturated long amount, so callers that move physical stock must
     * preserve this side-channel and never persist those generated resources.
     */
    public static Set<AEKey> collectUnboundedKeys(GridView grid) {
        Set<AEKey> unbounded = new HashSet<>();
        for (var drive : grid.getMachines(ECODriveBlockEntity.class)) {
            if (!drive.isMounted() || !drive.isOnline()) continue;
            var cell = drive.getCellInventory();
            if (cell instanceof ECOCreativeCell creative) unbounded.addAll(creative.configuredKeys());
            if (cell instanceof ExactAmountSource source) markUnbounded(source, unbounded);
        }
        for (IChestOrDrive host : NEMachineLookup.getMachines(grid, IChestOrDrive.class)) {
            if (!host.isPowered()) continue;
            for (int slot = 0; slot < host.getCellCount(); slot++) {
                StorageCell cell = cn.dancingsnow.neoecoae.platform.ae2.storage.NativeDriveReaders.cell(host, slot);
                if (cell instanceof ExactAmountSource source) markUnbounded(source, unbounded);

                if (cell != null && cn.dancingsnow.neoecoae.platform.ae2.storage.NativeDriveReaders
                    .cellItem(host, slot) instanceof ItemCreativeStorageCell) {
                    // Native ME drives expose AE2 creative cells as StorageCell and report only
                    // Integer.MAX_VALUE per key. Keep their actual unlimited semantics in the
                    // planner snapshot instead of mistaking that display count for finite stock.
                    unbounded.addAll(
                        cell.getAvailableStacks()
                            .keySet());
                }
            }
        }
        return unbounded;
    }

    private static void markUnbounded(ExactAmountSource source, Set<AEKey> target) {
        source.neoecoae$visitExactAmounts((key, amount) -> { if (amount.infinite()) target.add(key); });
    }
}
