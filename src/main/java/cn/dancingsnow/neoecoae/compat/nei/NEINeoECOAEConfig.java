package cn.dancingsnow.neoecoae.compat.nei;

import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.item.ItemStack;
import net.minecraftforge.common.MinecraftForge;

import cn.dancingsnow.neoecoae.NeoECOAE;
import cn.dancingsnow.neoecoae.Tags;
import cn.dancingsnow.neoecoae.platform.registry.NativeContent;
import cn.dancingsnow.neoecoae.platform.registry.WorkstationMachines;
import cn.dancingsnow.neoecoae.platform.ui.crafting.ECOCraftConfirmGui;
import cn.dancingsnow.neoecoae.platform.ui.upload.PatternUploadClient;
import codechicken.nei.api.API;
import codechicken.nei.api.IConfigureNEI;
import codechicken.nei.event.NEIRegisterHandlerInfosEvent;
import codechicken.nei.guihook.GuiContainerManager;
import codechicken.nei.guihook.IContainerObjectHandler;
import codechicken.nei.recipe.HandlerInfo;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/** Discovered by NEI on the client after native recipes have been installed. */
public final class NEINeoECOAEConfig implements IConfigureNEI, IContainerObjectHandler {

    @Override
    public void loadConfig() {
        GuiContainerManager.addObjectHandler(this);
        API.registerUsageHandler(new ECOCellViewHandler());
        for (var kind : WorldTransformRecipeHandler.installedKinds()) {
            var handler = new WorldTransformRecipeHandler(kind);
            API.registerRecipeHandler(handler);
            API.registerUsageHandler(handler);
            API.addRecipeCatalyst(kind.icon(), handler);
        }
        for (var kind : WorkstationRecipeHandler.Kind.values()) {
            var handler = new WorkstationRecipeHandler(kind);
            API.registerRecipeHandler(handler);
            API.registerUsageHandler(handler);
            API.addRecipeCatalyst(new ItemStack(WorkstationMachines.WORKSTATION), handler);
            if (kind != WorkstationRecipeHandler.Kind.INTEGRATED) {
                API.addRecipeCatalyst(
                    new ItemStack(WorkstationMachines.LARGE_INTEGRATED_WORKING_STATION_CASING.value()),
                    handler);
                API.addRecipeCatalyst(
                    new ItemStack(WorkstationMachines.LARGE_INTEGRATED_WORKING_STATION_INTERFACE.value()),
                    handler);
                API.addRecipeCatalyst(
                    new ItemStack(WorkstationMachines.LARGE_INTEGRATED_WORKING_STATION_INPUT_HATCH.value()),
                    handler);
                API.addRecipeCatalyst(
                    new ItemStack(WorkstationMachines.LARGE_INTEGRATED_WORKING_STATION_OUTPUT_HATCH.value()),
                    handler);
            }
        }
        API.hideItem(new ItemStack(cn.dancingsnow.neoecoae.platform.minecraft.FluidDisplayItem.INSTANCE));
        API.hideItem(new ItemStack(cn.dancingsnow.neoecoae.platform.ae2.crafting.TemporaryCraftingOrder.INSTANCE));
        MinecraftForge.EVENT_BUS.register(this);
        cpw.mods.fml.common.FMLCommonHandler.instance()
            .bus()
            .register(NEIBookmarkSupport.INSTANCE);
        if (cpw.mods.fml.common.Loader.isModLoaded("neenergistics"))
            MinecraftForge.EVENT_BUS.register(new NEEWorkstationSupport());
        // NEI's first handler-info event precedes plugin loading; also install the initial entries.
        registerHandlerInfo(new NEIRegisterHandlerInfosEvent());
    }

    @SubscribeEvent
    public void registerHandlerInfo(NEIRegisterHandlerInfosEvent event) {
        for (var kind : WorldTransformRecipeHandler.installedKinds()) {
            event.registerHandlerInfo(
                    new HandlerInfo.Builder(kind.id(), getName(), NeoECOAE.MODID)
                            .setDisplayStack(kind.icon())
                            .setWidth(166)
                            .setHeight(WorldTransformRecipeHandler.HEIGHT)
                            .setShowOverlayButton(false)
                            .build()
            );
        }
        event.registerHandlerInfo(
            new HandlerInfo.Builder(ECOCellViewHandler.class, getName(), NeoECOAE.MODID)
                .setDisplayStack(new ItemStack(NativeContent.item("eco_item_storage_cell_16m")))
                .setWidth(ECOCellViewHandler.WIDTH)
                .setHeight(ECOCellViewHandler.HEIGHT)
                .setMultipleWidgetsAllowed(false)
                .setShowOverlayButton(false)
                .setShowFavoritesButton(false)
                .build());
        for (var kind : WorkstationRecipeHandler.Kind.values()) event.registerHandlerInfo(
            new HandlerInfo.Builder(kind.id(), getName(), NeoECOAE.MODID)
                .setDisplayStack(new ItemStack(WorkstationMachines.WORKSTATION))
                .setWidth(166)
                .setHeight(kind.height())
                // Pattern transfer applies to machine recipes; coolant entries are not patternable.
                .setShowOverlayButton(kind != WorkstationRecipeHandler.Kind.COOLING)
                .build());
    }

    @Override
    public boolean shouldShowTooltip(GuiContainer gui) {
        // The floating upload window keeps drawing this container, but owns all mouse interaction.
        if (PatternUploadClient.obscures(gui)) return false;
        // Like AE2's native confirmation screen, ECO draws its own tooltip for the hovered material.
        return !(gui instanceof ECOCraftConfirmGui confirm) || confirm.getHoveredStack() == null;
    }

    @Override
    public ItemStack getStackUnderMouse(GuiContainer gui, int mouseX, int mouseY) {
        // AE2 already supplies the hovered stack for NEI recipes, usages and bookmarks.
        return null;
    }

    @Override
    public boolean objectUnderMouse(GuiContainer gui, int mouseX, int mouseY) {
        return false;
    }

    @Override
    public void guiTick(GuiContainer gui) {}

    @Override
    public void refresh(GuiContainer gui) {}

    @Override
    public void load(GuiContainer gui) {}

    @Override
    public String getName() {
        return "Neo ECO AE Extension";
    }

    @Override
    public String getVersion() {
        return Tags.VERSION;
    }
}
