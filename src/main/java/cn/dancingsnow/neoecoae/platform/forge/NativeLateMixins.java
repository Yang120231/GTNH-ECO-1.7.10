package cn.dancingsnow.neoecoae.platform.forge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import com.gtnewhorizon.gtnhmixins.ILateMixinLoader;
import com.gtnewhorizon.gtnhmixins.LateMixin;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.relauncher.FMLLaunchHandler;

/** Native mod classes are transformed after FML has discovered their actual jars. */
@LateMixin
public final class NativeLateMixins implements ILateMixinLoader {

    @Override
    public String getMixinConfig() {
        return "mixins.neoecoae.platform.json";
    }

    @Override
    public List<String> getMixins(Set<String> loadedMods) {
        List<String> mixins = new ArrayList<>();
        if (!loadedMods.contains("appliedenergistics2")) return mixins;
        mixins.addAll(
            Arrays.asList(
                "NetworkInventoryHandlerMixin",
                "NetworkItemListMixin",
                "DriveCellRestrictionMixin",
                "StorageBusMountMixin",
                "CraftingCpuPublicationMixin",
                "CraftingPatternPublicationMixin",
                "PatternTermEncodeMixin",
                "PatternTerminalSourceMixin",
                "ProcessingTargetMixin",
                "NetworkMonitorMixin",
                "ContainerCraftConfirmAccessor",
                "NativeCraftingCalculationTimeMixin",
                "NativeLiteCalculationTimeMixin",
                "ContainerCraftAmountMixin",
                "ContainerCraftConfirmStartMixin",
                "RemoteTileGuiReachMixin"));
        if (loadedMods.contains("gregtech")) {
            mixins.add("GTProcessingControllerMixin");
            mixins.add("GTRemoteGuiReachMixin");
        }
        if (loadedMods.contains("programmablehatches")) {
            mixins.add("ProgrammableCircuitHoistMixin");
            var mod = Loader.instance()
                .getIndexedModList()
                .get("programmablehatches");
            if (mod != null && mod.getVersion()
                .matches("0\\.2\\.1p[1-4](-beta)?")) mixins.add("ProgrammableCircuitBufferMixin");
        }
        // The NEI route capture only exists on the physical client.
        if (loadedMods.contains("neenergistics")) {
            mixins.add("NEEPatternRemovalMixin");
            mixins.add("NEETemporaryPatternMixin");
        }
        if (FMLLaunchHandler.side()
            .isClient() && loadedMods.contains("NotEnoughItems")) {
            mixins.add("NeiPatternRouteMixin");
            mixins.add("NEIBookmarkContainerMixin");
            mixins.add("NEIBookmarkPullMixin");
        }
        if (FMLLaunchHandler.side()
            .isClient() && loadedMods.contains("neenergistics")) mixins.add("NEECraftingPreviewMixin");
        if (FMLLaunchHandler.side()
            .isClient() && loadedMods.contains("blockrenderer6343")) mixins.add("StructurePreviewChannelsMixin");
        if (FMLLaunchHandler.side()
            .isClient() && loadedMods.contains("guidenh")) mixins.add("GuideStructureBlockStatsMixin");
        if (FMLLaunchHandler.side()
            .isClient() && loadedMods.contains("blockrenderer6343")
            && loadedMods.contains("neenergistics")) mixins.add("StructureMaterialOrderMixin");
        return mixins;
    }
}
