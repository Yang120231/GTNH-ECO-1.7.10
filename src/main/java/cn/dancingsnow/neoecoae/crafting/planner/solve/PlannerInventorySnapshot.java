package cn.dancingsnow.neoecoae.crafting.planner.solve;

import cn.dancingsnow.neoecoae.crafting.amount.PlannerAmount;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cn.dancingsnow.neoecoae.platform.jdk.JdkCompat;

/** Immutable exact stock shared by calculation probes and candidate retries. */
public final class PlannerInventorySnapshot {

    private final AEKey[] keys;
    private final PlannerAmount[] amounts;
    private final java.util.Map<AEKey, PlannerAmount> exactAmounts;
    private final java.util.Set<AEKey> unboundedKeys;

    private PlannerInventorySnapshot(java.util.Map<AEKey, PlannerAmount> inventory,
        java.util.Set<AEKey> unboundedKeys) {
        java.util.Map<AEKey, PlannerAmount> positive = new java.util.LinkedHashMap<>();
        inventory.forEach((key, amount) -> {
            java.util.Objects.requireNonNull(key);
            java.util.Objects.requireNonNull(amount);
            if (amount.signum() < 0) throw new IllegalArgumentException("Negative inventory amount");
            if (amount.signum() > 0) positive.put(key, amount);
        });
        inventory = positive;
        this.keys = new AEKey[inventory.size()];
        this.amounts = new PlannerAmount[inventory.size()];
        this.unboundedKeys = JdkCompat.setCopyOf(unboundedKeys);
        int index = 0;
        for (var entry : inventory.entrySet()) {
            keys[index] = entry.getKey();
            amounts[index++] = entry.getValue();
        }
        this.exactAmounts = JdkCompat.mapCopyOf(inventory);
    }

    public static PlannerInventorySnapshot of(KeyCounter inventory) {
        return of(inventory, JdkCompat.setOf());
    }

    public static PlannerInventorySnapshot of(KeyCounter inventory, java.util.Set<AEKey> unboundedKeys) {
        var amounts = new java.util.LinkedHashMap<AEKey, PlannerAmount>();
        for (var entry : inventory) {
            if (entry.getLongValue() <= 0) continue;
            amounts.put(entry.getKey(), PlannerAmount.of(entry.getLongValue()));
        }
        return new PlannerInventorySnapshot(amounts, unboundedKeys);
    }

    public static PlannerInventorySnapshot exact(java.util.Map<AEKey, PlannerAmount> inventory,
        java.util.Set<AEKey> unboundedKeys) {
        return new PlannerInventorySnapshot(inventory, unboundedKeys);
    }

    private Integer contentHash;

    int contentHash() {
        Integer hash = contentHash;
        if (hash == null) contentHash = hash = 31 * exactAmounts.hashCode() + unboundedKeys.hashCode();
        return hash;
    }

    boolean sameContent(PlannerInventorySnapshot other) {
        return this == other || contentHash() == other.contentHash() && unboundedKeys.equals(other.unboundedKeys)
            && exactAmounts.equals(other.exactAmounts);
    }

    PlannerInventorySnapshot remainingAfter(java.util.Map<AEKey, PlannerAmount> consumed,
        java.util.Set<AEKey> unbounded) {
        if (unbounded.equals(unboundedKeys)) return withoutReserved(consumed);
        java.util.Map<AEKey, PlannerAmount> remaining = new java.util.LinkedHashMap<>(exactAmounts);
        consumed.forEach((key, used) -> {
            if (!unbounded.contains(key) && remaining.containsKey(key)) remaining.put(
                key,
                remaining.get(key)
                    .subtract(used)
                    .max(PlannerAmount.ZERO));
        });
        return exact(remaining, unbounded);
    }

    public java.util.Map<AEKey, PlannerAmount> amounts() {
        return exactAmounts;
    }

    public PlannerAmount amountOf(AEKey key) {
        return exactAmounts.getOrDefault(key, PlannerAmount.ZERO);
    }

    public java.util.Set<AEKey> unboundedKeys() {
        return unboundedKeys;
    }

    void initialize(PlannerCounter target) {
        for (int i = 0; i < keys.length; i++) target.set(keys[i], amounts[i]);
        unboundedKeys.forEach(target::setUnbounded);
    }

    public boolean isUnbounded(AEKey key) {
        return unboundedKeys.contains(key);
    }

    /** The same stock with {@code reserved} amounts set aside; unbounded keys stay unbounded. */
    PlannerInventorySnapshot withoutReserved(java.util.Map<AEKey, PlannerAmount> reserved) {
        if (reserved.isEmpty()) return this;
        var remaining = new java.util.LinkedHashMap<AEKey, PlannerAmount>();
        for (int i = 0; i < keys.length; i++) {
            PlannerAmount held = reserved.get(keys[i]);
            PlannerAmount amount = amounts[i];
            if (held != null && !unboundedKeys.contains(keys[i])) {
                amount = amount.subtract(held)
                    .max(PlannerAmount.ZERO);
            }
            remaining.put(keys[i], amount);
        }
        return new PlannerInventorySnapshot(remaining, unboundedKeys);
    }

    /** Independent bounded projection for APIs that still require long-valued stock. */
    public KeyCounter toKeyCounter() {
        KeyCounter result = new KeyCounter();
        for (int i = 0; i < keys.length; i++) result.set(
            keys[i],
            amounts[i].min(PlannerAmount.of(Long.MAX_VALUE))
                .longValueExact());
        unboundedKeys.forEach(key -> result.set(key, Long.MAX_VALUE));
        return result;
    }
}
