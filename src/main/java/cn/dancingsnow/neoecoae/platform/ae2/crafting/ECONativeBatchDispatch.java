package cn.dancingsnow.neoecoae.platform.ae2.crafting;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.common.util.ForgeDirection;

import org.jetbrains.annotations.Nullable;

import appeng.api.implementations.tiles.ICraftingMachine;
import appeng.api.networking.crafting.ICraftingMedium;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.storage.data.IAEStack;
import appeng.api.util.IInterfaceViewable;
import appeng.container.ContainerNull;
import appeng.helpers.DualityInterface;
import appeng.helpers.IInterfaceHost;
import appeng.util.inv.MEInventoryCrafting;
import cn.dancingsnow.neoecoae.api.me.provider.ECOIndeterminateBatchException;
import cn.dancingsnow.neoecoae.compat.proghatches.ProgrammableHatchCrafting;
import cn.dancingsnow.neoecoae.platform.ae2.key.AEKey;
import cn.dancingsnow.neoecoae.platform.ae2.key.GenericStack;
import cn.dancingsnow.neoecoae.platform.ae2.key.KeyCounter;
import cn.dancingsnow.neoecoae.platform.gt.NativeGregTech;

/**
 * The one batching decision for real native media, shared by ECO-planned and AE2-planned jobs.
 *
 * <p>
 * Any medium is treated with AE2's own contract: {@code pushPattern} returning true owns the whole table it was given.
 * A linear processing pattern is therefore pushed as one table carrying {@code copies} times its inputs, and the
 * copy count is learned per medium and pattern by {@link Ramp}: a fully taken push doubles, a refused one halves, an
 * occupied target is retried next tick. No class names or registrations are involved; only live safety checks
 * (blocking mode, crafting lock, pattern optimization, single-copy targets) keep a medium at one copy.
 * </p>
 */
public final class ECONativeBatchDispatch {

    /** Largest number of pattern copies carried by one push. */
    public static final long MAX_COPIES = 16_384L;
    /** Delay before a medium that refused a single copy is offered a batch again. */
    public static final long PROBE_INTERVAL_TICKS = 2L;

    private static final String GT_INPUT_BUS = "gregtech.api.metatileentity.implementations.MTEHatchInputBus";
    private static final String GT_INPUT_HATCH = "gregtech.api.metatileentity.implementations.MTEHatchInput";

    /** Outcome of one real submission. */
    public enum Visit {
        /** The whole table was taken and has already left the medium. */
        FULL,
        /** The whole table was taken but is still waiting in the medium's send buffer. */
        BUFFERED,
        /** The medium refused this size. */
        REJECTED,
        /** The medium is busy, blocked or locked; the same size is retried next tick. */
        OCCUPIED
    }

    private ECONativeBatchDispatch() {}

    /**
     * Learned copy counts, keyed weakly by the physical medium and then by its native pattern. Learning outlives a
     * job (and the job-scoped provider cursors), so a medium that took a full batch once is offered one again
     * instead of re-probing from one copy. Both execution paths read the same entries; dispatch is server-thread only.
     */
    private static final Map<ICraftingMedium, Map<ICraftingPatternDetails, Ramp>> RAMPS = new WeakHashMap<>();

    private static final ClassValue<AssemblerSize> ASSEMBLER_SIZE = new ClassValue<>() {

        @Override
        protected AssemblerSize computeValue(Class<?> type) {
            // GTNL names the long crafting metadata setAssemblerSize; GT Never Reset prefixes it with gtnr$.
            var plain = AssemblerSize.find(type, "setAssemblerSize", "getAssemblerSize");
            return plain.available() ? plain
                : AssemblerSize.find(type, "gtnr$setAssemblerSize", "gtnr$getAssemblerSize");
        }
    };

    /** The shared learned copy count of one medium and native pattern. */
    public static Ramp ramp(ICraftingMedium medium, ICraftingPatternDetails pattern) {
        synchronized (RAMPS) {
            return RAMPS.computeIfAbsent(medium, ignored -> new WeakHashMap<>())
                .computeIfAbsent(pattern, ignored -> new Ramp());
        }
    }

    /**
     * Whether the medium declares, through AE2's pattern optimization switch, that it takes multiplied processing
     * patterns. Such a medium is offered the whole remaining batch at once; only a refusal makes it probe. AE2
     * interfaces forward into a neighbour of unknown capacity, so they keep probing.
     */
    public static boolean declaresScaledPatterns(ICraftingMedium medium) {
        if (!(medium instanceof IInterfaceViewable viewable) || medium instanceof DualityInterface) return false;
        try {
            return viewable.allowsPatternOptimization();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /**
     * A crafting-pattern provider (an assembler matrix) may size its work from the table's assembler metadata
     * instead of the stack amounts, so a multi-copy table is only safe when that metadata can be set and read back.
     */
    private static boolean readsAssemblerSize(ICraftingMedium medium) {
        if (!(medium instanceof IInterfaceViewable viewable)) return false;
        try {
            return viewable.isCraftingPatternProvider();
        } catch (RuntimeException | LinkageError unavailable) {
            return true;
        }
    }

    /** Live reason this medium only takes single copies right now, or {@code null} when it may batch. */
    @Nullable
    public static String singleCopyReason(ICraftingMedium medium) {
        if (medium.getBlockingMode() == ICraftingMedium.BlockingMode.BLOCKING) return "blocking_mode";
        if (readsAssemblerSize(medium) && !ASSEMBLER_SIZE.get(MEInventoryCrafting.class)
            .available()) return "assembler_size_unavailable";
        if (!(medium instanceof DualityInterface duality)) return null;
        if (NativeCraftingProvider.hasCraftingLock(duality)) return "crafting_lock";
        if (duality.getConfigManager()
            .getSetting(appeng.api.config.Settings.PATTERN_OPTIMIZATION) != appeng.api.config.YesNo.YES)
            return "optimization_disabled";
        return interfaceTargetReason(duality);
    }

    /** Whether this published pattern may be pushed to the medium as a multi-copy table right now. */
    public static boolean canBatch(ICraftingMedium medium, NativePatternDetails published) {
        return isBatchablePattern(published) && singleCopyReason(medium) == null;
    }

    /** Immutable pattern facts: a linear processing pattern with real inputs and outputs. */
    public static boolean isBatchablePattern(IPatternDetails pattern) {
        return pattern instanceof NativePatternDetails && pattern.supportsPushInputsToExternalInventory()
            && pattern.getInputs().length > 0
            && !pattern.getOutputs()
                .isEmpty();
    }

    /** Copies one push may carry: {@link #MAX_COPIES}, bounded so every native int-sized stack stays exact. */
    public static long copyLimit(KeyCounter[] perCopyInputs) {
        var totals = new java.util.HashMap<AEKey, Long>();
        try {
            for (var counter : perCopyInputs) for (var entry : counter) {
                if (entry.getLongValue() > 0) totals.merge(entry.getKey(), entry.getLongValue(), Math::addExact);
            }
        } catch (ArithmeticException overflow) {
            return 1L;
        }
        long limit = MAX_COPIES;
        for (long amount : totals.values()) limit = Math.min(limit, Integer.MAX_VALUE / amount);
        return Math.max(1L, limit);
    }

    /**
     * One real push of {@code copies} pattern copies. {@code totalInputs} holds the whole batch and is cleared when
     * the medium takes it. Throws {@link ECOIndeterminateBatchException} when ownership cannot be known.
     */
    public static Visit dispatch(ICraftingMedium medium, NativePatternDetails published, KeyCounter[] totalInputs,
        long copies) {
        if (copies < 1L || copies > 1L && !canBatch(medium, published)) return Visit.REJECTED;
        var table = processingTable(published, totalInputs, copies);
        if (table == null || !applyAssemblerSize(table, copies)) return Visit.REJECTED;
        if (push(medium, published.nativeDetails(), table)) {
            for (var counter : totalInputs) counter.clear();
            return isFullyInserted(medium) ? Visit.FULL : Visit.BUFFERED;
        }
        return isOccupied(medium) ? Visit.OCCUPIED : Visit.REJECTED;
    }

    /** AE2 interfaces expose unfinished outgoing transfers; other media are done once they accept. */
    public static boolean isFullyInserted(ICraftingMedium medium) {
        return !(medium instanceof DualityInterface duality) || NativeProcessingAccess.isSendBufferEmpty(duality);
    }

    /** Does the medium's refusal describe a transient blocker rather than the size of the offer? */
    public static boolean isOccupied(ICraftingMedium medium) {
        try {
            if (medium.isBusy()) return true;
            var reason = medium.getScheduledReason();
            return reason == appeng.util.ScheduledReason.BLOCKING_MODE
                || reason == appeng.util.ScheduledReason.LOCK_MODE
                || reason == appeng.util.ScheduledReason.SOMETHING_STUCK
                || reason == appeng.util.ScheduledReason.NO_TARGET
                || reason == appeng.util.ScheduledReason.NOT_ENOUGH_INGREDIENTS
                || reason == appeng.util.ScheduledReason.SAME_NETWORK;
        } catch (RuntimeException | LinkageError noHint) {
            return true; // The refusal is settled; a missing diagnostic is not capacity feedback.
        }
    }

    /**
     * The processing table AE2 would hand over, scaled: the pattern's physical slots (holes and repeated
     * ingredients included) times {@code copies}. Substituted inputs that no longer match the slots fall back to
     * one slot per input stack.
     */
    @Nullable
    static MEInventoryCrafting processingTable(NativePatternDetails pattern, KeyCounter[] inputs, long copies) {
        var ordered = orderedTable(pattern, inputs, copies);
        return ordered != null ? ordered : stackTable(pattern, inputs);
    }

    @Nullable
    private static MEInventoryCrafting orderedTable(NativePatternDetails pattern, KeyCounter[] inputHolder,
        long copies) {
        var remaining = new KeyCounter();
        for (var counter : inputHolder) for (var entry : counter) {
            if (entry.getLongValue() <= 0) throw new IllegalArgumentException("Nonpositive native dispatch input");
            remaining.set(entry.getKey(), Math.addExact(remaining.get(entry.getKey()), entry.getLongValue()));
        }
        GenericStack[] sparse = pattern.getSparseInputs();
        if (remaining.isEmpty() || sparse.length == 0) return null;
        var table = new MEInventoryCrafting(new ContainerNull(), sparse.length, 1);
        for (int slot = 0; slot < sparse.length; slot++) {
            GenericStack input = sparse[slot];
            if (input == null) continue;
            long amount = Math.multiplyExact(input.amount(), copies);
            if (remaining.get(input.what()) < amount) return null;
            var stack = input.what()
                .toNative(amount);
            if (stack == null) return null;
            table.setInventorySlotContents(slot, stack);
            remaining.remove(input.what(), amount);
        }
        return remaining.isEmpty() ? table : null;
    }

    @Nullable
    private static MEInventoryCrafting stackTable(NativePatternDetails pattern, KeyCounter[] inputs) {
        var stacks = new ArrayList<IAEStack<?>>();
        for (var counter : inputs) for (var entry : counter) {
            if (entry.getLongValue() <= 0) throw new IllegalArgumentException("Nonpositive native dispatch input");
            var stack = entry.getKey()
                .toNative(entry.getLongValue());
            if (stack == null)
                throw new IllegalArgumentException("Resource has no native dispatch channel: " + entry.getKey());
            stacks.add(stack);
        }
        if (stacks.isEmpty()) {
            return pattern.getInputs().length == 0 && NativePatternDetails.mightHaveEmptyInputs(pattern.nativeDetails())
                ? new MEInventoryCrafting(new ContainerNull(), 3, 3)
                : null;
        }
        var table = new MEInventoryCrafting(new ContainerNull(), stacks.size(), 1);
        for (int slot = 0; slot < stacks.size(); slot++) table.setInventorySlotContents(slot, stacks.get(slot));
        return table;
    }

    /**
     * Stamps the copy count into the table's assembler metadata and reads it back. The scaled stack amounts stay in
     * the table too, so a medium that counts amounts and one that counts the metadata both see {@code copies}. Without
     * the metadata only a single copy is safe.
     */
    static boolean applyAssemblerSize(MEInventoryCrafting table, long copies) {
        var access = ASSEMBLER_SIZE.get(table.getClass());
        if (!access.available()) return copies == 1L;
        try {
            access.setter()
                .invoke(table, copies);
            return Long.valueOf(copies)
                .equals(
                    access.getter()
                        .invoke(table));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    @com.github.bsideup.jabel.Desugar
    private record AssemblerSize(@Nullable Method setter, @Nullable Method getter) {

        boolean available() {
            return setter != null && getter != null;
        }

        static AssemblerSize find(Class<?> type, String setterName, String getterName) {
            try {
                Method setter = type.getMethod(setterName, long.class);
                Method getter = type.getMethod(getterName);
                return getter.getReturnType() == long.class ? new AssemblerSize(setter, getter)
                    : new AssemblerSize(null, null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) {
                return new AssemblerSize(null, null);
            }
        }
    }

    /** Native push; a refusal that changed the table, or a throw, leaves ownership unknown. */
    static boolean push(ICraftingMedium medium, ICraftingPatternDetails details, MEInventoryCrafting table) {
        var before = new ArrayList<IAEStack<?>>();
        var beforeItems = new ArrayList<ItemStack>();
        for (int i = 0; i < table.getSizeInventory(); i++) {
            var stack = table.getAEStackInSlot(i);
            before.add(stack == null ? null : stack.copy());
            beforeItems.add(cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks.copy(table.getStackInSlot(i)));
        }
        boolean accepted;
        try {
            accepted = medium.pushPattern(details, table);
        } catch (RuntimeException | Error failure) {
            throw new ECOIndeterminateBatchException(
                "Native medium ownership is uncertain after dispatch failure",
                failure);
        }
        if (!accepted) for (int i = 0; i < table.getSizeInventory(); i++) {
            var previous = before.get(i);
            var current = table.getAEStackInSlot(i);
            boolean same = previous == null ? current == null
                : current != null && previous.getStackSize() == current.getStackSize()
                    && java.util.Objects.equals(AEKey.fromNative(previous), AEKey.fromNative(current));
            if (!same || !ItemStack.areItemStacksEqual(beforeItems.get(i), table.getStackInSlot(i)))
                throw new ECOIndeterminateBatchException("Native medium mutated rejected inputs", null);
        }
        return accepted;
    }

    /** Faces an AE2 interface pushes to that cannot receive a scaled table through its inventory adaptor. */
    @Nullable
    private static String interfaceTargetReason(DualityInterface duality) {
        boolean programmable = cpw.mods.fml.common.Loader.isModLoaded("programmablehatches");
        IInterfaceHost host = NativeProcessingAccess.pushHost(duality);
        TileEntity origin = host == null ? null : host.getTileEntity();
        if (origin == null || origin.getWorldObj() == null) return "single_copy";
        for (ForgeDirection direction : host.getTargets()) {
            int x = origin.xCoord + direction.offsetX;
            int y = origin.yCoord + direction.offsetY;
            int z = origin.zCoord + direction.offsetZ;
            if (y < 0 || y >= origin.getWorldObj()
                .getHeight()) continue;
            if (!origin.getWorldObj()
                .blockExists(x, y, z)) return "single_copy";
            TileEntity target = origin.getWorldObj()
                .getTileEntity(x, y, z);
            if (programmable && ProgrammableHatchCrafting.requiresSingleCopy(target, direction.getOpposite()))
                return "single_copy";
            // This face receives the plan directly, outside AE2's inventory adaptor and pending-send buffer.
            if (target instanceof ICraftingMachine machine) {
                try {
                    if (machine.acceptsPlans()) return "single_copy";
                } catch (RuntimeException | LinkageError unavailable) {
                    return "single_copy";
                }
            }
            Object meta = NativeGregTech.metaTile(target);
            if (meta != null) {
                String type = meta.getClass()
                    .getName();
                if (GT_INPUT_BUS.equals(type) || GT_INPUT_HATCH.equals(type)) return "limited_gt_input";
            }
        }
        return null;
    }

    /**
     * Adaptive copy count of one medium and pattern, kept across ticks by the caller. A visit is one run of pushes in
     * one tick: {@link #begin}, then {@link #offer}/{@link #record} per push until record returns false.
     *
     * <p>
     * A fully taken push doubles the next offer (up to {@link #MAX_COPIES}); a refused push halves it and pauses
     * growth for {@link #PROBE_INTERVAL_TICKS}; an occupied target, or one whose send buffer is not empty yet, keeps
     * the size and is retried next tick.
     * </p>
     */
    public static final class Ramp {

        private long size = 1L;
        private long nextDispatchTick = Long.MIN_VALUE;
        private long nextFallbackTick = Long.MIN_VALUE;
        private long nextGrowTick = Long.MIN_VALUE;
        private long next = 1L;
        private long owned;
        private boolean growing;
        private boolean direct;
        /** A size refusal was seen: grow from the learned size instead of offering everything again. */
        private boolean limited;

        /** Learned copies per push. */
        public long size() {
            return size;
        }

        /** Whether a batch may be offered this tick. */
        public boolean canDispatch(long tick) {
            return tick >= nextDispatchTick && tick >= nextFallbackTick;
        }

        /** Whether the ordinary one-copy push may be tried this tick. */
        public boolean canFallback(long tick) {
            return tick >= nextFallbackTick;
        }

        public long nextDispatchTick() {
            return nextDispatchTick;
        }

        public long nextFallbackTick() {
            return nextFallbackTick;
        }

        /** Copies accepted during the current visit. */
        public long owned() {
            return owned;
        }

        /** Nothing can be offered now (no stock or power): come back next tick without learning anything. */
        public void retryNextTick(long tick) {
            nextDispatchTick = Math.max(nextDispatchTick, tick + 1);
        }

        /** Starts a visit; returns the first offer size, or 0 when this medium must wait. */
        public long begin(long tick) {
            return begin(tick, false);
        }

        /**
         * Starts a visit. A medium that {@linkplain #declaresScaledPatterns declares} multiplied patterns is offered
         * {@link #MAX_COPIES} straight away (the caller still bounds it by what remains). Once it refuses a size it
         * is treated like any other medium: halve, then double again from the learned size.
         */
        public long begin(long tick, boolean declared) {
            owned = 0L;
            growing = tick >= nextGrowTick;
            direct = declared && growing && !limited;
            next = Math.min(direct ? MAX_COPIES : size, MAX_COPIES);
            return canDispatch(tick) ? next : 0L;
        }

        /** Size of the next push given what remains to send. */
        public long offer(long remaining) {
            return Math.max(1L, Math.min(next, Math.min(remaining, MAX_COPIES)));
        }

        /**
         * Learns from one push; returns whether this visit should push again. A full push that cannot grow the size
         * (capped, limited by what remained, or growth paused) ends the visit so other media get their share.
         */
        public boolean record(long offered, Visit visit, long tick) {
            switch (visit) {
                case FULL -> {
                    owned += offered;
                    size = Math.max(size, offered);
                    if (!growing || offered != next || next >= MAX_COPIES) return false;
                    next = Math.min(MAX_COPIES, next * 2L);
                    return true;
                }
                case BUFFERED -> {
                    // Taken, but the target could not swallow it yet: keep a size it can.
                    if (owned == 0L && offered == next) size = Math.max(1L, Math.min(size, offered / 2L));
                    owned += offered;
                    nextGrowTick = tick + PROBE_INTERVAL_TICKS;
                    nextDispatchTick = nextFallbackTick = tick + 1;
                    return false;
                }
                case OCCUPIED -> {
                    nextDispatchTick = nextFallbackTick = tick + 1;
                    return false;
                }
                default -> {
                    nextGrowTick = tick + PROBE_INTERVAL_TICKS;
                    // A target filled by earlier pushes of this visit says nothing about their size.
                    if (owned > 0L) {
                        nextDispatchTick = nextFallbackTick = tick + 1;
                        return false;
                    }
                    // A direct offer is the whole remainder, so its refusal is capacity feedback: halve from it.
                    if (direct && offered < next) next = offered;
                    // An offer cut short by stock or power is not the learned size; let the one-copy push try.
                    if (offered < next) {
                        nextDispatchTick = tick + 1;
                        return false;
                    }
                    limited = true;
                    if (offered > 1L) {
                        size = next = Math.max(1L, offered / 2L);
                        growing = false;
                        return true; // Halving strictly decreases to one.
                    }
                    size = 1L;
                    nextFallbackTick = tick + 1; // This was already an ordinary one-copy refusal.
                    nextDispatchTick = tick + PROBE_INTERVAL_TICKS;
                    return false;
                }
            }
        }
    }
}
