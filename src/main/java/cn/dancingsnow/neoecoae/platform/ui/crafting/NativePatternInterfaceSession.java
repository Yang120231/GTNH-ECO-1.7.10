package cn.dancingsnow.neoecoae.platform.ui.crafting;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;

import cn.dancingsnow.neoecoae.blocks.entity.ECOMachineInterfaceBlockEntity;
import cn.dancingsnow.neoecoae.blocks.entity.crafting.ECOCraftingPatternBusBlockEntity;
import cn.dancingsnow.neoecoae.impl.storage.transfer.ECOTransferQuarantine;
import cn.dancingsnow.neoecoae.multiblock.cluster.NECraftingCluster;
import cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks;
import cn.dancingsnow.neoecoae.platform.minecraft.RegistryAccess;
import cn.dancingsnow.neoecoae.platform.nbt.CompoundTag;
import cn.dancingsnow.neoecoae.platform.nbt.ListTag;
import cn.dancingsnow.neoecoae.platform.ui.NativeSnapshotSession;

/** Bounded viewport of physical pattern slots. Tokens bind each click to its original bus, slot and stack. */
public final class NativePatternInterfaceSession extends NativeSnapshotSession {

    private final ECOMachineInterfaceBlockEntity<?> host;
    private final IdentityHashMap<ECOCraftingPatternBusBlockEntity, Map<Integer, Target>> slots = new IdentityHashMap<>();
    private final Map<Integer, Target> targets = new HashMap<>();
    // Names belong to the viewing client's language. Only bounded match results return to the server.
    private final Map<Integer, Boolean> searchMatches = new HashMap<>();
    private final List<Target> searchProbe = new ArrayList<>();
    private int probeSerial, pendingProbe, answeredProbe;
    private String matchedInputs = "", matchedOutputs = "";
    private static final int SEARCH_BATCH = 24;
    static final int ACTION_INSERT_CARRIED = 5, ACTION_QUICK_MOVE = 6, ACTION_REPLACE = 7;
    /** Extra rows sent above and below the visible six. */
    private static final int WINDOW_MARGIN = 4;
    /** Minimum gap between viewport requests while the player drags or wheels. */
    private static final long VIEWPORT_REQUEST_MS = 100;
    private volatile String inputs = "", outputs = "";
    private volatile int offset;
    private static final int OPERATION_TRANSFER = 1, OPERATION_ORGANIZE = 2;
    static final int TRANSFER_DONE = 0, TRANSFER_UNAVAILABLE = 1, TRANSFER_NO_TARGET = 2;
    private int serial, recovered, remaining, duplicates;
    private int lastOperation, operationSerial, transferState;
    private int transferred, alreadyPresent, noSpace, incompatible;

    public NativePatternInterfaceSession(ECOMachineInterfaceBlockEntity<?> host) {
        super(host);
        this.host = host;
    }

    public String search(boolean output) {
        return output ? outputs : inputs;
    }

    public void search(boolean output, String query) {
        String bounded = query == null ? "" : query.substring(0, Math.min(128, query.length()));
        if (bounded.equals(output ? outputs : inputs)) return;
        if (output) outputs = bounded;
        else inputs = bounded;
        offset = 0;
        // The client mirrors the server's reset so its local viewport starts at the top of the new results.
        viewOffset = requestedOffset = 0;
    }

    private List<ECOCraftingPatternBusBlockEntity> buses() {
        if (!(host.getCluster() instanceof NECraftingCluster) || host.getCluster()
            .isDestroyed()) return java.util.Collections.emptyList();
        var buses = new ArrayList<>(((NECraftingCluster) host.getCluster()).getPatternDomainBuses());
        buses.sort(
            Comparator.comparingLong(
                bus -> bus.getBlockPos()
                    .asLong()));
        return buses;
    }

    @Override
    protected CompoundTag capture() {
        var buses = buses();
        slots.keySet()
            .removeIf(bus -> !buses.contains(bus));
        targets.values()
            .removeIf(target -> !buses.contains(target.bus));
        var matches = new ArrayList<Target>();
        var unknown = new ArrayList<Target>();
        String inputQuery = inputs.toLowerCase(Locale.ROOT)
            .trim(),
            outputQuery = outputs.toLowerCase(Locale.ROOT)
                .trim();
        // StringSyncValue can update the query on the network thread; invalidate server state only during capture.
        if (!inputQuery.equals(matchedInputs) || !outputQuery.equals(matchedOutputs)) {
            matchedInputs = inputQuery;
            matchedOutputs = outputQuery;
            searchMatches.clear();
            searchProbe.clear();
            pendingProbe = 0;
        }
        int occupied = 0;
        for (var bus : buses) for (int index = 0; index < bus.getInternalInventory()
            .size(); index++) {
                ItemStack stack = bus.getInternalInventory()
                    .getStackInSlot(index);
                if (!ItemStacks.isEmpty(stack)) occupied++;
                var inventoryTargets = slots.computeIfAbsent(bus, ignored -> new HashMap<>());
                Target target = inventoryTargets.get(index);
                if (target == null || !ItemStack.areItemStacksEqual(target.expected, stack)) {
                    if (target != null) targets.remove(target.token);
                    target = new Target(++serial, bus, index, ItemStack.copyItemStack(stack));
                    inventoryTargets.put(index, target);
                    targets.put(target.token, target);
                }
                if (inputQuery.isEmpty() && outputQuery.isEmpty()
                    || Boolean.TRUE.equals(searchMatches.get(target.token))) matches.add(target);
                else if (!ItemStacks.isEmpty(stack) && !searchMatches.containsKey(target.token)
                    && unknown.size() < SEARCH_BATCH) unknown.add(target);
            }
        searchMatches.keySet()
            .retainAll(targets.keySet());
        if (inputQuery.isEmpty() && outputQuery.isEmpty()) {
            searchProbe.clear();
            pendingProbe = 0;
        } else if (pendingProbe == 0 || searchProbe.stream()
            .anyMatch(target -> targets.get(target.token) != target)) {
                searchProbe.clear();
                searchProbe.addAll(unknown);
                pendingProbe = searchProbe.isEmpty() ? 0
                    : (probeSerial = probeSerial == Integer.MAX_VALUE ? 1 : probeSerial + 1);
            }
        int rows = (matches.size() + 8) / 9;
        offset = Math.max(0, Math.min(Math.max(0, rows - 6), offset));
        var tag = new CompoundTag();
        tag.putBoolean("searching", !inputQuery.isEmpty() || !outputQuery.isEmpty());
        tag.putInt("searchProbe", pendingProbe);
        if (pendingProbe != 0) {
            tag.putString("inputQuery", inputQuery);
            tag.putString("outputQuery", outputQuery);
            var probe = new ListTag();
            for (var target : searchProbe) probe.add(ItemStacks.save(RegistryAccess.EMPTY, target.expected));
            tag.put("searchStacks", probe);
        }
        tag.putInt("offset", offset);
        tag.putInt("rows", rows);
        tag.putInt("occupied", occupied);
        tag.putInt("recovered", recovered);
        tag.putInt("remaining", remaining);
        tag.putInt("duplicates", duplicates);
        tag.putInt("operation", lastOperation);
        tag.putInt("operationSerial", operationSerial);
        tag.putInt("transferState", transferState);
        tag.putInt("transferred", transferred);
        tag.putInt("alreadyPresent", alreadyPresent);
        tag.putInt("noSpace", noSpace);
        tag.putInt("incompatible", incompatible);
        tag.putBoolean("online", host.isTargetOnline());
        var page = new ListTag();
        // Send a few rows around the viewport so the client can scroll locally before the next snapshot arrives.
        int pageStart = Math.max(0, offset - WINDOW_MARGIN) * 9;
        tag.putInt("pageStart", pageStart);
        for (int index = pageStart; index < Math.min(matches.size(), (offset + 6 + WINDOW_MARGIN) * 9); index++) {
            var target = matches.get(index);
            var row = new CompoundTag();
            row.putInt("token", target.token);
            row.put("stack", ItemStacks.save(RegistryAccess.EMPTY, target.expected));
            row.put("display", ItemStacks.save(RegistryAccess.EMPTY, target.display(this)));
            row.putLong(
                "bus",
                target.bus.getBlockPos()
                    .asLong());
            row.putInt("slot", target.slot);
            page.add(row);
        }
        tag.put("page", page);
        return tag;
    }

    /** Match the modern pattern slot: show its primary product while retaining the physical pattern for clicks. */
    ItemStack displayStack(ItemStack stack) {
        if (ItemStacks.isEmpty(stack) || !(stack.getItem() instanceof appeng.api.implementations.ICraftingPatternItem))
            return stack;
        try {
            var pattern = ((appeng.api.implementations.ICraftingPatternItem) stack.getItem())
                .getPatternForItem(stack, host.getWorldObj());
            if (pattern != null && pattern.getOutputs() != null) for (var output : pattern.getOutputs()) {
                if (output != null && !ItemStacks.isEmpty(output.getItemStack())) return output.getItemStack();
            }
        } catch (RuntimeException invalid) { /* Keep malformed patterns visible so players can remove them. */ }
        return stack;
    }

    /** Runs from the existing widget update on the client thread, never while decoding a network packet. */
    void matchClientSearch() {
        if (host.getWorldObj() == null || !host.getWorldObj().isRemote) return;
        var snapshot = state();
        int request = snapshot.getInt("searchProbe");
        if (request == 0 || request == answeredProbe) return;
        answeredProbe = request;
        String inputQuery = snapshot.getString("inputQuery"), outputQuery = snapshot.getString("outputQuery");
        var stacks = snapshot.getList("searchStacks", 10);
        int mask = 0;
        for (int index = 0; index < Math.min(SEARCH_BATCH, stacks.size()); index++) {
            var stack = ItemStacks.parseOptional(RegistryAccess.EMPTY, stacks.getCompound(index));
            if (!inputQuery.isEmpty() && terms(stack, false).contains(inputQuery)
                || !outputQuery.isEmpty() && terms(stack, true).contains(outputQuery)) mask |= 1 << index;
        }
        // Negative action IDs identify the exact request; late replies cannot satisfy a newer query.
        action(-request, mask);
    }

    private String terms(ItemStack stack, boolean output) {
        if (ItemStacks.isEmpty(stack)) return "";
        try {
            var pattern = ((appeng.api.implementations.ICraftingPatternItem) stack.getItem())
                .getPatternForItem(stack, host.getWorldObj());
            if (pattern == null) return stack.getDisplayName()
                .toLowerCase(Locale.ROOT);
            var builder = new StringBuilder();
            var keys = output ? pattern.getCondensedOutputs() : pattern.getCondensedInputs();
            for (var key : keys) if (key != null) builder.append(
                key.getItemStack()
                    .getDisplayName())
                .append(' ');
            return builder.toString()
                .toLowerCase(Locale.ROOT);
        } catch (RuntimeException invalid) {
            return stack.getDisplayName()
                .toLowerCase(Locale.ROOT);
        }
    }

    @Override
    protected void apply(int action, int argument) {
        if (action < 0) {
            if (pendingProbe == 0 || action != -pendingProbe) return;
            for (int index = 0; index < searchProbe.size(); index++) {
                var target = searchProbe.get(index);
                if (targets.get(target.token) == target) searchMatches.put(target.token, (argument & 1 << index) != 0);
            }
            searchProbe.clear();
            pendingProbe = 0;
            return;
        }
        if (action == 0) {
            offset = Math.max(0, Math.min(65535, argument));
            return;
        }
        if (action == 3) {
            organize();
            return;
        }
        if (action == 4) {
            transfer();
            return;
        }
        if (action == ACTION_INSERT_CARRIED) {
            insertCarried();
            return;
        }
        if (action == ACTION_QUICK_MOVE) {
            quickMoveFromInventory(argument);
            return;
        }
        if (action != 1 && action != 2 && action != ACTION_REPLACE)
            throw new IllegalArgumentException("Unknown pattern preview action " + action);
        var target = targets.get(argument);
        if (target == null || !buses().contains(target.bus)
            || target.bus.isInvalid()
            || !ItemStack.areItemStacksEqual(
                target.expected,
                target.bus.getInternalInventory()
                    .getStackInSlot(target.slot)))
            return;
        var player = getSyncManager().getPlayer();
        var inventory = target.bus.getInternalInventory();
        ItemStack stack = inventory.getStackInSlot(target.slot), cursor = player.inventory.getItemStack();
        if (action == ACTION_REPLACE) {
            replace(target, cursor);
            return;
        }
        if (action == 2) {
            if (ItemStacks.isEmpty(stack)) return;
            var moving = stack.copy();
            if (!player.inventory.addItemStackToInventory(moving) && moving.stackSize == stack.stackSize) return;
            inventory.setStackInSlot(target.slot, moving.stackSize == 0 ? null : moving);
        } else if (ItemStacks.isEmpty(cursor)) {
            player.inventory.setItemStack(inventory.extractItem(target.slot, 1, false));
        } else if (ItemStacks.isEmpty(stack)) {
            if (holdsPattern(cursor, null)) return;
            player.inventory.setItemStack(inventory.insertItem(target.slot, cursor, false));
        }
        player.inventory.markDirty();
        cn.dancingsnow.neoecoae.platform.minecraft.NativePlayerInventory.syncMenu(player);
    }

    /** Insert the held pattern into the first free slot, anywhere on the buses. */
    private void insertCarried() {
        var player = getSyncManager().getPlayer();
        ItemStack cursor = player.inventory.getItemStack();
        if (ItemStacks.isEmpty(cursor)) return;
        ItemStack remaining = insertAnywhere(cursor);
        if (remaining == cursor) return;
        player.inventory.setItemStack(ItemStacks.isEmpty(remaining) ? null : remaining);
        player.inventory.markDirty();
        cn.dancingsnow.neoecoae.platform.minecraft.NativePlayerInventory.syncMenu(player);
    }

    /** Shift click on a pattern in the player's main inventory. */
    private void quickMoveFromInventory(int slot) {
        var player = getSyncManager().getPlayer();
        if (slot < 0 || slot >= player.inventory.mainInventory.length
            || !ItemStacks.isEmpty(player.inventory.getItemStack())) return;
        ItemStack stack = player.inventory.getStackInSlot(slot);
        if (ItemStacks.isEmpty(stack)) return;
        ItemStack remaining = insertAnywhere(stack);
        if (remaining == stack) return;
        player.inventory.setInventorySlotContents(slot, ItemStacks.isEmpty(remaining) ? null : remaining);
        player.inventory.markDirty();
        cn.dancingsnow.neoecoae.platform.minecraft.NativePlayerInventory.syncMenu(player);
    }

    /**
     * Puts one pattern into the first empty bus slot that accepts it. A pattern the buses already hold is refused,
     * matching the duplicate rule of the organize pass.
     *
     * @return {@code source} itself when nothing moved, otherwise what is left of it
     */
    private ItemStack insertAnywhere(ItemStack source) {
        if (ItemStacks.isEmpty(source) || holdsPattern(source, null)) return source;
        for (var bus : buses()) {
            if (bus.isInvalid()) continue;
            var inventory = bus.getInternalInventory();
            for (int slot = 0; slot < inventory.size(); slot++) {
                if (!ItemStacks.isEmpty(inventory.getStackInSlot(slot)) || !inventory.isItemValid(slot, source))
                    continue;
                ItemStack remaining = inventory.insertItem(slot, ItemStacks.copyWithCount(source, 1), false);
                if (ItemStacks.isEmpty(remaining)) return ItemStacks.copyWithCount(source, source.stackSize - 1);
            }
        }
        return source;
    }

    /** Swap the held pattern with the one in {@code target}. */
    private void replace(Target target, ItemStack cursor) {
        var player = getSyncManager().getPlayer();
        var inventory = target.bus.getInternalInventory();
        ItemStack old = inventory.getStackInSlot(target.slot);
        if (ItemStacks.isEmpty(cursor) || !inventory.isItemValid(target.slot, cursor) || holdsPattern(cursor, target))
            return;
        if (ItemStacks.isEmpty(old)) {
            player.inventory.setItemStack(
                inventory.insertItem(target.slot, ItemStacks.copyWithCount(cursor, 1), false) == null
                    ? ItemStacks.copyWithCount(cursor, cursor.stackSize - 1)
                    : cursor);
        } else if (cursor.stackSize == 1) {
            inventory.setStackInSlot(target.slot, cursor.copy());
            player.inventory.setItemStack(old.copy());
        } else {
            // The hand still holds more of the new pattern, so the old one goes to the inventory. Bus slots hold a
            // single pattern, so this either moves it whole or not at all.
            if (!player.inventory.addItemStackToInventory(ItemStacks.copyWithCount(old, 1))) return;
            inventory.setStackInSlot(target.slot, ItemStacks.copyWithCount(cursor, 1));
            player.inventory.setItemStack(ItemStacks.copyWithCount(cursor, cursor.stackSize - 1));
        }
        player.inventory.markDirty();
        cn.dancingsnow.neoecoae.platform.minecraft.NativePlayerInventory.syncMenu(player);
    }

    /** Whether any bus slot, other than {@code except}, already holds this exact pattern. */
    private boolean holdsPattern(ItemStack pattern, Target except) {
        if (ItemStacks.isEmpty(pattern)) return false;
        for (var bus : buses()) {
            var inventory = bus.getInternalInventory();
            for (int slot = 0; slot < inventory.size(); slot++) {
                if (except != null && except.bus == bus && except.slot == slot) continue;
                ItemStack held = inventory.getStackInSlot(slot);
                if (!ItemStacks.isEmpty(held) && held.getItem() == pattern.getItem()
                    && held.getItemDamage() == pattern.getItemDamage()
                    && ItemStack.areItemStackTagsEqual(held, pattern)) return true;
            }
        }
        return false;
    }

    /**
     * Compacts every bus into one ordered run: recovers invalid and duplicate patterns to the player, then lays the
     * rest out by primary product so the preview reads alphabetically from its first slot.
     */
    private void organize() {
        lastOperation = OPERATION_ORGANIZE;
        recovered = remaining = duplicates = 0;
        operationSerial++;
        var seen = new java.util.HashSet<cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey>();
        var retained = new ArrayList<Sorted>();
        var positions = new ArrayList<Target>();
        var player = getSyncManager().getPlayer();
        for (var bus : buses()) for (int slot = 0; slot < bus.getInternalInventory()
            .size(); slot++) {
                var inventory = bus.getInternalInventory();
                var stack = inventory.getStackInSlot(slot);
                positions.add(new Target(0, bus, slot, null));
                if (ItemStacks.isEmpty(stack)) continue;
                boolean duplicate = !seen.add(cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey.of(stack));
                boolean invalid = !duplicate && !inventory.isItemValid(slot, stack);
                if (duplicate || invalid) {
                    var moving = stack.copy();
                    if (player.inventory.addItemStackToInventory(moving) || moving.stackSize < stack.stackSize) {
                        if (duplicate) duplicates++;
                        else recovered++;
                        if (moving.stackSize > 0) retained.add(new Sorted(moving, sortKey(moving)));
                    } else {
                        remaining++;
                        retained.add(new Sorted(stack.copy(), sortKey(stack)));
                    }
                } else retained.add(new Sorted(stack.copy(), sortKey(stack)));
            }
        retained.sort(Comparator.comparing(sorted -> sorted.key));
        for (int index = 0; index < positions.size(); index++) {
            var position = positions.get(index);
            var inventory = position.bus.getInternalInventory();
            ItemStack next = index < retained.size() ? retained.get(index).stack : null;
            // Rewriting an unchanged slot would still invalidate its catalog entry and dirty the bus.
            if (!ItemStack.areItemStacksEqual(inventory.getStackInSlot(position.slot), next))
                inventory.setStackInSlot(position.slot, next);
        }
        player.inventory.markDirty();
        cn.dancingsnow.neoecoae.platform.minecraft.NativePlayerInventory.syncMenu(player);
    }

    /** Primary product name first, then its registry identity, so equal names still order deterministically. */
    String sortKey(ItemStack pattern) {
        ItemStack output = displayStack(pattern);
        boolean decoded = output != pattern;
        String name = ItemStacks.isEmpty(output) ? "" : output.getDisplayName();
        Object id = ItemStacks.isEmpty(output) ? null
            : net.minecraft.item.Item.itemRegistry.getNameForObject(output.getItem());
        String nbt = pattern.getTagCompound() == null ? ""
            : pattern.getTagCompound()
                .toString();
        // Undecodable patterns sort last so the readable ones stay together at the top.
        return (decoded ? "0" : "1") + name.toLowerCase(Locale.ROOT)
            + '\u0000'
            + id
            + '\u0000'
            + String.format("%08d", ItemStacks.isEmpty(output) ? 0 : output.getItemDamage())
            + '\u0000'
            + nbt;
    }

    /**
     * Moves crafting patterns out of every other pattern host on the grid into free bus slots. Patterns the buses
     * already hold are cleared from their source and refunded as a blank pattern into the network.
     */
    private void transfer() {
        lastOperation = OPERATION_TRANSFER;
        transferred = alreadyPresent = noSpace = incompatible = 0;
        transferState = TRANSFER_DONE;
        operationSerial++;
        var grid = host.getMainNode()
            .getGrid();
        if (grid == null || !host.getMainNode()
            .isOnline()) {
            transferState = TRANSFER_UNAVAILABLE;
            return;
        }
        var buses = buses();
        if (buses.isEmpty()) {
            transferState = TRANSFER_NO_TARGET;
            return;
        }
        // Index the buses once: free slots in preview order and the patterns they already hold. Inserting through
        // insertItem would decode the pattern again for every occupied slot it walks past.
        var free = new java.util.ArrayDeque<Target>();
        var present = new java.util.HashSet<cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey>();
        for (var bus : buses) for (int slot = 0; slot < bus.getInternalInventory()
            .size(); slot++) {
                ItemStack stack = bus.getInternalInventory()
                    .getStackInSlot(slot);
                if (ItemStacks.isEmpty(stack)) free.add(new Target(0, bus, slot, null));
                else present.add(cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey.of(stack));
            }
        var seen = java.util.Collections.newSetFromMap(new IdentityHashMap<IInventory, Boolean>());
        for (var node : grid.nativeGrid()
            .getNodes()) {
            Object machine;
            IInventory source;
            try {
                machine = node.getMachine();
                if (!(machine instanceof appeng.api.util.IInterfaceViewable) || machine.getClass()
                    .getName()
                    .startsWith("cn.dancingsnow.neoecoae.")) continue;
                source = ((appeng.api.util.IInterfaceViewable) machine).getPatterns();
            } catch (RuntimeException rebuilding) {
                continue;
            }
            if (source == null || !seen.add(source)) continue;
            boolean changed = false;
            for (int slot = 0; slot < source.getSizeInventory(); slot++) {
                var stack = source.getStackInSlot(slot);
                if (ItemStacks.isEmpty(stack)
                    || !(stack.getItem() instanceof appeng.api.implementations.ICraftingPatternItem)) continue;
                if (!isCraftingPattern(stack)) {
                    incompatible++;
                    continue;
                }
                var key = cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey.of(stack);
                if (present.contains(key)) {
                    long refunded = refundBlank(grid, source, slot, stack);
                    if (refunded == stack.stackSize) alreadyPresent++;
                    else if (refunded >= 0L) noSpace++;
                    changed |= refunded != 0L;
                    continue;
                }
                var target = free.poll();
                if (target == null) {
                    noSpace++;
                    continue;
                }
                target.bus.getInternalInventory()
                    .setStackInSlot(target.slot, ItemStacks.copyWithCount(stack, 1));
                present.add(key);
                ItemStack duplicates = stack.stackSize > 1 ? ItemStacks.copyWithCount(stack, stack.stackSize - 1)
                    : null;
                source.setInventorySlotContents(slot, duplicates);
                if (duplicates != null) {
                    long refunded = refundBlank(grid, source, slot, duplicates);
                    if (refunded >= 0L && refunded < duplicates.stackSize) noSpace++;
                }
                transferred++;
                changed = true;
            }
            if (changed) source.markDirty();
        }
    }

    private boolean isCraftingPattern(ItemStack stack) {
        try {
            var pattern = ((appeng.api.implementations.ICraftingPatternItem) stack.getItem())
                .getPatternForItem(stack, host.getWorldObj());
            return pattern != null && pattern.isCraftable();
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private long refundBlank(cn.dancingsnow.neoecoae.platform.ae2.grid.GridView grid, IInventory origin, int slot,
        ItemStack pattern) {
        int count = pattern.stackSize;
        var blank = appeng.api.AEApi.instance()
            .definitions()
            .materials()
            .blankPattern()
            .maybeStack(count)
            .orNull();
        if (blank == null) return 0L;
        var key = cn.dancingsnow.neoecoae.platform.ae2.key.AEItemKey.of(blank);
        cn.dancingsnow.neoecoae.platform.ae2.storage.MEStorage inventory;
        var source = cn.dancingsnow.neoecoae.platform.ae2.grid.IActionSource.ofMachine(host);
        long offered;
        try {
            inventory = grid.getStorageService()
                .getInventory();
            offered = ECOTransferQuarantine
                .check(inventory.insert(key, count, appeng.api.config.Actionable.SIMULATE, source), count);
        } catch (RuntimeException failedProbe) {
            return 0L;
        }
        if (offered == 0L) return 0L;
        int notOffered = count - (int) offered;
        ItemStack residual = ItemStacks.copyWithCount(pattern, notOffered);
        ItemStack original = pattern.copy();
        try {
            origin.setInventorySlotContents(slot, residual);
        } catch (RuntimeException failure) {
            if (ItemStack.areItemStacksEqual(origin.getStackInSlot(slot), residual))
                origin.setInventorySlotContents(slot, original);
            throw failure;
        }
        if (!ItemStack.areItemStacksEqual(origin.getStackInSlot(slot), residual)) return 0L;
        long refunded = host.patternRefunds()
            .attempt(key, offered, () -> inventory.insert(key, offered, appeng.api.config.Actionable.MODULATE, source));
        if (refunded < 0L) host.setChanged();
        else if (refunded < offered)
            origin.setInventorySlotContents(slot, ItemStacks.copyWithCount(original, count - (int) refunded));
        return refunded;
    }

    // ---- Client viewport. The client owns the visible row; the server only follows it to refill the window. ----
    private int viewOffset = -1, requestedOffset = -1;
    private long lastRequest;
    // Decoded stacks by token. A token always names the same immutable pattern, so its stacks never go stale, and
    // reusing the same ItemStack lets per-identity render caches hit while scrolling.
    private final Map<Integer, ItemStack[]> decoded = new java.util.LinkedHashMap<Integer, ItemStack[]>(
        256,
        0.75F,
        true) {

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, ItemStack[]> eldest) {
            return size() > 1024;
        }
    };

    public int maxOffset() {
        return Math.max(0, state().getInt("rows") - 6);
    }

    /** The first visible row, as the client currently shows it. */
    public int viewOffset() {
        if (viewOffset < 0) viewOffset = requestedOffset = state().getInt("offset");
        return Math.max(0, Math.min(maxOffset(), viewOffset));
    }

    /** Moves the client viewport at once; the server window follows through {@link #flushViewport()}. */
    public void scrollTo(int row) {
        viewOffset = Math.max(0, Math.min(maxOffset(), row));
        flushViewport();
    }

    /** Sends the newest viewport row, at most once per {@link #VIEWPORT_REQUEST_MS}. Called every client tick. */
    public void flushViewport() {
        if (viewOffset < 0 || viewOffset == requestedOffset) return;
        long now = System.currentTimeMillis();
        if (now - lastRequest < VIEWPORT_REQUEST_MS) return;
        lastRequest = now;
        requestedOffset = viewOffset;
        action(0, viewOffset);
    }

    /** Entry for a visible cell (0..53), or an empty tag when the window does not cover it yet. */
    public CompoundTag entry(int index) {
        var snapshot = state();
        var page = snapshot.getList("page", 10);
        int local = viewOffset() * 9 + index - snapshot.getInt("pageStart");
        return local >= 0 && local < page.size() ? page.getCompound(local) : new CompoundTag();
    }

    private ItemStack[] decoded(CompoundTag entry) {
        int token = entry.getInt("token");
        if (token == 0) return null;
        var stacks = decoded.get(token);
        if (stacks == null) {
            stacks = new ItemStack[] { ItemStacks.parseOptional(RegistryAccess.EMPTY, entry.getCompound("display")),
                ItemStacks.parseOptional(RegistryAccess.EMPTY, entry.getCompound("stack")) };
            decoded.put(token, stacks);
        }
        return stacks;
    }

    /** Primary product shown in a visible cell. */
    public ItemStack display(int index) {
        var stacks = decoded(entry(index));
        return stacks == null ? null : stacks[0];
    }

    /** The physical pattern in a visible cell. */
    public ItemStack pattern(int index) {
        var stacks = decoded(entry(index));
        return stacks == null ? null : stacks[1];
    }

    private static final class Sorted {

        final ItemStack stack;
        final String key;

        Sorted(ItemStack stack, String key) {
            this.stack = stack;
            this.key = key;
        }
    }

    private static final class Target {

        final int token, slot;
        final ECOCraftingPatternBusBlockEntity bus;
        final ItemStack expected;
        // AE2 decodes a pattern (crafting ones run a recipe search) on every getPatternForItem call. expected is a
        // private immutable copy and a slot change creates a new Target, so decode it once.
        private ItemStack display;
        private boolean displayResolved;

        Target(int token, ECOCraftingPatternBusBlockEntity bus, int slot, ItemStack expected) {
            this.token = token;
            this.bus = bus;
            this.slot = slot;
            this.expected = expected;
        }

        ItemStack display(NativePatternInterfaceSession session) {
            if (!displayResolved) {
                display = session.displayStack(expected);
                displayResolved = true;
            }
            return display;
        }
    }
}
