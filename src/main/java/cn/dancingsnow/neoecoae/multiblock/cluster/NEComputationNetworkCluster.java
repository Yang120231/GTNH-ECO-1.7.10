package cn.dancingsnow.neoecoae.multiblock.cluster;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToLongFunction;

import net.minecraft.item.ItemStack;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingRequester;
import cn.dancingsnow.neoecoae.api.capability.ECOFeature;
import cn.dancingsnow.neoecoae.api.computation.ECOComputationCells;
import cn.dancingsnow.neoecoae.blocks.entity.computation.ECOComputationDriveBlockEntity;
import cn.dancingsnow.neoecoae.blocks.entity.computation.ECOComputationSystemBlockEntity;
import cn.dancingsnow.neoecoae.crafting.amount.NEMath;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CpuSelectionMode;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingSubmitErrorCode;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingSubmitResult;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingPlan;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingSubmitResult;
import cn.dancingsnow.neoecoae.platform.ae2.grid.GridView;
import cn.dancingsnow.neoecoae.platform.ae2.grid.IActionSource;

/**
 * Logical pooling of 2-8 network-switch-equipped computation hosts sharing a frequency and ME grid.
 * This object owns no AE2 grid-node identity of its own - every member still owns its own real
 * hardware, jobs, and grid presence. It only supplies the pooled admission numbers that make the
 * group read, to AE2 and to players, as a single aggregated host.
 */
public class NEComputationNetworkCluster {

    private final List<NEComputationCluster> members = new ArrayList<>();

    public void configure(List<NEComputationCluster> newMembers) {
        this.members.clear();
        this.members.addAll(newMembers);
        this.members.sort(
            Comparator.comparing(
                member -> member.getController()
                    .getBlockPos(),
                Comparator.<cn.dancingsnow.neoecoae.platform.minecraft.BlockPos>comparingInt(pos -> pos.getX())
                    .thenComparingInt(pos -> pos.getY())
                    .thenComparingInt(pos -> pos.getZ())));
        synchronizeSelectionMode();
    }

    /** Uses the stable leader's persisted value when a logical computation network is (re)formed. */
    private void synchronizeSelectionMode() {
        if (members.isEmpty()) {
            return;
        }
        CpuSelectionMode mode = cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.first(members)
            .getSelectionMode();
        for (NEComputationCluster member : members) {
            member.applyNetworkSelectionMode(mode);
        }
    }

    public void setSelectionMode(CpuSelectionMode mode) {
        for (NEComputationCluster member : members) {
            member.applyNetworkSelectionMode(mode);
        }
    }

    public List<NEComputationCluster> getMembers() {
        return members;
    }

    public int getNormalSwitchHostCount() {
        int count = 0;
        for (NEComputationCluster member : members) {
            ECOComputationSystemBlockEntity controller = member.getController();
            if (controller != null && controller.hasNormalNetworkSwitch()) {
                count++;
            }
        }
        return count;
    }

    public int getHighEnergySwitchHostCount() {
        int count = 0;
        for (NEComputationCluster member : members) {
            ECOComputationSystemBlockEntity controller = member.getController();
            if (controller != null && controller.hasHighEnergyNetworkSwitch()) {
                count++;
            }
        }
        return count;
    }

    public boolean isLeader(NEComputationCluster member) {
        return !members.isEmpty() && cn.dancingsnow.neoecoae.platform.jdk.JdkCompat.first(members) == member;
    }

    private long sumMultiplied(ToLongFunction<NEComputationCluster> getter) {
        long total = 0;
        for (NEComputationCluster member : members) {
            long multiplier = members.size() > 1 ? member.getNetworkMultiplier() : 1;
            total = NEMath.saturatingAdd(total, NEMath.saturatingMultiply(getter.applyAsLong(member), multiplier));
        }
        return total;
    }

    /**
     * Exactly 8 members, all at max tier, max structural build length, and high-energy switches -
     * the unconditional endgame override. No cooling-controller precondition.
     */
    public boolean isEndgameEligible() {
        if (members.size() != 8) {
            return false;
        }
        List<EndgameHost> topology = new ArrayList<>(members.size());
        for (NEComputationCluster member : members) {
            ECOComputationSystemBlockEntity controller = member.getController();
            if (controller == null) {
                return false;
            }
            topology.add(
                new EndgameHost(
                    controller.getTier()
                        .supportsFeature(ECOFeature.VIRTUAL_CRAFTING),
                    member.getThreadingCores()
                        .size() == controller.getMaxBuildLength(),
                    controller.hasHighEnergyNetworkSwitch(),
                    hasAllDriveSlotsFilled(member)));
        }
        return isEndgameTopologyEligible(topology);
    }

    static boolean isEndgameTopologyEligible(List<EndgameHost> topology) {
        if (topology == null || topology.size() != 8) {
            return false;
        }
        for (EndgameHost host : topology) {
            if (host == null || !host.maxTier()
                || !host.maxBuildLength()
                || !host.highEnergyNetworkSwitch()
                || !host.allDriveSlotsFilled()) {
                return false;
            }
        }
        return true;
    }

    static boolean areAllDriveSlotsFilled(List<ItemStack> driveStacks) {
        if (driveStacks == null || driveStacks.isEmpty()) {
            return false;
        }
        for (ItemStack stack : driveStacks) {
            if (ECOComputationCells.describe(stack) == null) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasAllDriveSlotsFilled(NEComputationCluster member) {
        List<ItemStack> driveStacks = new ArrayList<>(
            member.getUpperDrives()
                .size()
                + member.getLowerDrives()
                    .size());
        for (ECOComputationDriveBlockEntity drive : member.getUpperDrives()) {
            driveStacks.add(drive.getCellStack());
        }
        for (ECOComputationDriveBlockEntity drive : member.getLowerDrives()) {
            driveStacks.add(drive.getCellStack());
        }
        return areAllDriveSlotsFilled(driveStacks);
    }

    /**
     * Lang-key suffixes for every unmet endgame precondition, each at most once, in display order.
     */
    static List<String> endgameBlockers(List<NEComputationCluster> members) {
        List<String> blockers = new ArrayList<>();
        if (members.size() != 8) {
            blockers.add("host_count");
        }
        boolean wrongTier = false, wrongLength = false, noHighEnergySwitch = false, drivesMissing = false;
        for (NEComputationCluster member : members) {
            ECOComputationSystemBlockEntity controller = member.getController();
            if (controller != null) {
                wrongTier |= !controller.getTier()
                    .supportsFeature(ECOFeature.VIRTUAL_CRAFTING);
                wrongLength |= member.getThreadingCores()
                    .size() != controller.getMaxBuildLength();
                noHighEnergySwitch |= !controller.hasHighEnergyNetworkSwitch();
            }
            drivesMissing |= !hasAllDriveSlotsFilled(member);
        }
        if (wrongTier) blockers.add("tier");
        if (wrongLength) blockers.add("max_length");
        if (noHighEnergySwitch) blockers.add("high_energy_switch");
        if (drivesMissing) blockers.add("drives");
        return blockers;
    }

    public List<String> getEndgameBlockers() {
        return endgameBlockers(members);
    }

    @com.github.bsideup.jabel.Desugar
    record EndgameHost(boolean maxTier, boolean maxBuildLength, boolean highEnergyNetworkSwitch,
        boolean allDriveSlotsFilled) {}

    public int getTotalThreads() {
        if (isEndgameEligible()) {
            return Integer.MAX_VALUE;
        }
        long total = sumMultiplied(NEComputationCluster::getOwnMaxThreads);
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    public int getTotalParallelism() {
        if (isEndgameEligible()) {
            return Integer.MAX_VALUE;
        }
        long total = sumMultiplied(NEComputationCluster::getCPUAccelerators);
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    public int getTotalFullParallelism() {
        if (isEndgameEligible()) {
            return Integer.MAX_VALUE;
        }
        long total = sumMultiplied(NEComputationCluster::getFullCPUAccelerators);
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    public long getTotalStorageCapacity() {
        if (isEndgameEligible()) {
            return Long.MAX_VALUE;
        }
        return sumMultiplied(NEComputationCluster::getTotalStorage);
    }

    public long getPooledAvailableStorage() {
        long capacity = getTotalStorageCapacity();
        long usedBytes = getReservedStorage();
        return capacity - Math.min(capacity, usedBytes);
    }

    long getReservedStorage() {
        long usedBytes = 0;
        for (NEComputationCluster member : members) {
            usedBytes = NEMath.saturatingAdd(usedBytes, member.getOwnUsedStorage());
        }
        return usedBytes;
    }

    boolean reservationsFit() {
        return getReservedStorage() <= getTotalStorageCapacity();
    }

    boolean hasPendingCapacity() {
        for (NEComputationCluster member : members) if (member.hasPendingCapacity()) return true;
        return false;
    }

    int getActiveCPUCount() {
        int total = 0;
        for (var member : members) total += member.getActiveCPUs()
            .size();
        return total;
    }

    boolean hasFreeThread(IGrid grid) {
        if (grid == null || hasPendingCapacity() || getActiveCPUCount() >= getTotalThreads()) return false;
        boolean free = false;
        for (var member : members) {
            if (member.hasUnvalidatedRemoval()) return false;
            var node = member.getNode();
            free |= member.isActive() && node != null && node.getGrid() == grid && member.hasLocalFreeSlot();
        }
        return free;
    }

    public ICraftingSubmitResult submitJob(GridView grid, ICraftingPlan job, IActionSource src,
        ICraftingRequester requestingMachine) {
        if (hasPendingCapacity()) return CraftingSubmitResult.CPU_OFFLINE;
        boolean anyActive = false;
        for (NEComputationCluster member : members) {
            if (member.hasUnvalidatedRemoval()) return CraftingSubmitResult.CPU_OFFLINE;
            anyActive |= member.isActive();
        }
        if (!anyActive) {
            return CraftingSubmitResult.CPU_OFFLINE;
        }
        // Finished jobs must not keep pooled threads or bytes until the next crafting-cache tick.
        for (NEComputationCluster member : members) {
            member.pruneInactiveCPUs();
        }
        if (!hasFreeThread(grid.nativeGrid())) return CraftingSubmitResult.CPU_BUSY;
        if (job.bytes() > getPooledAvailableStorage()) {
            return CraftingSubmitResult.CPU_TOO_SMALL;
        }
        ICraftingSubmitResult lastResult = null;
        for (NEComputationCluster member : members) {
            ICraftingSubmitResult result = member.trySpawnLocalJob(grid, job, src, requestingMachine);
            if (result != null) {
                if (result.successful()) {
                    return result;
                }
                // Members share this ME grid. A material deficit cannot be fixed by choosing another member.
                if (result.errorCode() == CraftingSubmitErrorCode.MISSING_INGREDIENT) return result;
                lastResult = result;
            }
        }
        return lastResult == null ? CraftingSubmitResult.NO_CPU_FOUND : lastResult;
    }
}
