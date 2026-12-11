package cn.dancingsnow.neoecoae.platform.ui.crafting;

import net.minecraft.entity.player.EntityPlayer;

import com.cleanroommc.modularui.api.drawable.IDrawable;
import com.cleanroommc.modularui.api.layout.IViewport;
import com.cleanroommc.modularui.api.widget.Interactable;
import com.cleanroommc.modularui.drawable.GuiDraw;
import com.cleanroommc.modularui.drawable.Stencil;
import com.cleanroommc.modularui.screen.ModularPanel;
import com.cleanroommc.modularui.screen.viewport.ModularGuiContext;
import com.cleanroommc.modularui.theme.WidgetThemeEntry;
import com.cleanroommc.modularui.value.sync.PanelSyncManager;
import com.cleanroommc.modularui.value.sync.StringSyncValue;
import com.cleanroommc.modularui.widget.ParentWidget;
import com.cleanroommc.modularui.widget.Widget;
import com.cleanroommc.modularui.widgets.ButtonWidget;
import com.cleanroommc.modularui.widgets.textfield.TextFieldWidget;

import cn.dancingsnow.neoecoae.blocks.entity.ECOMachineInterfaceBlockEntity;
import cn.dancingsnow.neoecoae.platform.minecraft.BlockPos;
import cn.dancingsnow.neoecoae.platform.minecraft.Component;
import cn.dancingsnow.neoecoae.platform.minecraft.ItemStacks;
import cn.dancingsnow.neoecoae.platform.ui.NativeHostSideBar;
import cn.dancingsnow.neoecoae.platform.ui.NativePageLayout;
import cn.dancingsnow.neoecoae.platform.ui.NativeText;
import cn.dancingsnow.neoecoae.platform.ui.NativeUiDraw;
import cn.dancingsnow.neoecoae.platform.ui.NativeUiStyle;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/** The original 195x237 pattern manager; the preview addresses the real network buses. */
public final class NativeCraftingInterfacePages {

    private static final int COLUMNS = 9, ROWS = 6, CELL = 18;
    private static final int PREVIEW_WIDTH = COLUMNS * CELL, PREVIEW_HEIGHT = ROWS * CELL;
    private static final int THUMB_HEIGHT = 15, THUMB_TRAVEL = PREVIEW_HEIGHT - 2 - THUMB_HEIGHT;

    private NativeCraftingInterfacePages() {}

    public static ModularPanel create(ECOMachineInterfaceBlockEntity<?> host, EntityPlayer player,
        PanelSyncManager sync) {
        var session = new NativePatternInterfaceSession(host);
        sync.syncValue("crafting.patterns", session);
        sync.syncValue(
            "crafting.search.inputs",
            new StringSyncValue(() -> session.search(false), query -> session.search(false, query)).allowC2S());
        sync.syncValue(
            "crafting.search.outputs",
            new StringSyncValue(() -> session.search(true), query -> session.search(true, query)).allowC2S());
        var layout = new NativePageLayout("crafting/crafting_interface");
        var panel = cn.dancingsnow.neoecoae.platform.ui.NativeMachinePanel
            .create("neoecoae_crafting_interface", layout.width(), layout.height())
            .background(NativePageLayout.texture("neoecoae:textures/guis/pattern_manager.png", 0, 0, 195, 237));
        layout.children(panel, node -> {
            switch (node.get("custom")
                .getAsString()) {
                case "title":
                    return new NativeText(
                        () -> Component.translatable("gui.neoecoae.crafting_interface.title"),
                        1,
                        0x3f3d52);
                case "operation_status":
                    return new Widget<>();
                case "operation_indicator":
                    return new OperationIndicator(session);
                case "input_search":
                    return search(false);
                case "output_search":
                    return search(true);
                case "pattern_preview":
                    var preview = new Preview(session).size(PREVIEW_WIDTH, PREVIEW_HEIGHT);
                    for (int index = 0; index < COLUMNS * ROWS; index++) preview.child(
                        new Pattern(session, index).pos(index % COLUMNS * CELL, index / COLUMNS * CELL)
                            .size(CELL));
                    return preview;
                case "pattern_scrollbar":
                    return new Scrollbar(session).size(14, 108);
                case "side_controls":
                    return NativeHostSideBar.left(
                        true,
                        NativeHostSideBar.multilineButton(
                            () -> NativePageLayout.texture(NativeHostSideBar.ATLAS, 32, 48, 16, 16),
                            () -> withResult(
                                Component.translatable("gui.neoecoae.host.crafting.pattern_transfer"),
                                session,
                                1),
                            () -> session.action(4, 0)),
                        NativeHostSideBar.multilineButton(
                            () -> NativePageLayout.texture(NativeHostSideBar.ATLAS, 32, 64, 16, 16),
                            () -> withResult(
                                Component.translatable("gui.neoecoae.crafting_interface.preview.organize"),
                                session,
                                2),
                            () -> session.action(3, 0)));
                case "status_label":
                    var recent = new RecentResult(session);
                    return new NativeText(() -> {
                        if (recent.showing()) return result(session).get(0);
                        int rows = session.state()
                            .getInt("rows"), offset = session.viewOffset();
                        return rows == 0 ? Component.translatable(
                            session.state()
                                .getInt("searchProbe") != 0 ? "gui.neoecoae.crafting_interface.preview.searching"
                                    : "gui.neoecoae.crafting_interface.preview.no_results")
                            : Component.translatable(
                                "gui.neoecoae.crafting_interface.preview.rows",
                                offset + 1,
                                Math.min(rows, offset + 6),
                                rows);
                    }, 1, 0x3f3d52);
                case "transfer_progress":
                    return new Widget<>();
                case "player_inventory":
                    // Shift click a pattern in the inventory to put it into the first free bus slot.
                    return com.cleanroommc.modularui.widgets.SlotGroupWidget.playerInventory(
                        (index,
                            slot) -> new cn.dancingsnow.neoecoae.platform.ui.NativeQuickMoveSlot(
                                stack -> stack != null
                                    && stack.getItem() instanceof appeng.api.implementations.ICraftingPatternItem,
                                () -> session.action(NativePatternInterfaceSession.ACTION_QUICK_MOVE, index))
                                    .background(IDrawable.EMPTY));
                default:
                    throw new IllegalArgumentException("Unknown pattern manager node " + node);
            }
        });
        return panel;
    }

    /** Result lines of the last transfer or organize pass, as reported by the server snapshot. */
    static java.util.List<Component> result(NativePatternInterfaceSession session) {
        var state = session.state();
        var lines = new java.util.ArrayList<Component>();
        if (state.getInt("operation") == 1) {
            switch (state.getInt("transferState")) {
                case NativePatternInterfaceSession.TRANSFER_UNAVAILABLE:
                    lines.add(Component.translatable("gui.neoecoae.host.crafting.pattern_transfer.unavailable"));
                    break;
                case NativePatternInterfaceSession.TRANSFER_NO_TARGET:
                    lines.add(Component.translatable("gui.neoecoae.host.crafting.pattern_transfer.no_target"));
                    break;
                default:
                    lines.add(
                        Component.translatable(
                            "gui.neoecoae.host.crafting.pattern_transfer.result_primary",
                            state.getInt("transferred"),
                            state.getInt("alreadyPresent")));
                    lines.add(
                        Component.translatable(
                            "gui.neoecoae.host.crafting.pattern_transfer.result_secondary",
                            state.getInt("noSpace"),
                            state.getInt("incompatible")));
            }
        } else if (state.getInt("operation") == 2) {
            lines.add(
                Component.translatable(
                    "gui.neoecoae.crafting_interface.preview.organize.result_primary",
                    state.getInt("recovered"),
                    state.getInt("duplicates")));
            if (state.getInt("remaining") > 0) lines.add(
                Component.translatable(
                    "gui.neoecoae.crafting_interface.preview.organize.result_secondary",
                    state.getInt("remaining")));
        }
        return lines;
    }

    private static java.util.List<Component> withResult(Component title, NativePatternInterfaceSession session,
        int operation) {
        var lines = new java.util.ArrayList<Component>();
        lines.add(title);
        if (session.state()
            .getInt("operation") == operation) lines.addAll(result(session));
        return lines;
    }

    /** Shows the newest result in the status line for a few seconds after the server reports a new pass. */
    private static final class RecentResult {

        private final NativePatternInterfaceSession session;
        private int seenSerial = -1;
        private long until;

        RecentResult(NativePatternInterfaceSession session) {
            this.session = session;
        }

        boolean showing() {
            int serial = session.state()
                .getInt("operationSerial");
            if (seenSerial < 0) seenSerial = serial;
            else if (serial != seenSerial) {
                seenSerial = serial;
                until = System.currentTimeMillis() + 6000;
            }
            return System.currentTimeMillis() < until && !result(session).isEmpty();
        }
    }

    private static TextFieldWidget search(boolean output) {
        return new TextFieldWidget().setMaxLength(128)
            .autoUpdateOnChange(true)
            .setTextColor(0xffffffff)
            .background(IDrawable.EMPTY)
            .disableHoverBackground()
            .padding(2, 0)
            .hintText(
                Component
                    .translatable("gui.neoecoae.crafting_interface.preview.search." + (output ? "output" : "inputs"))
                    .getString())
            .hintColor(0xffa0a0a0)
            .syncHandler("crafting.search." + (output ? "outputs" : "inputs"))
            .tooltipDynamic(
                lines -> lines.add(
                    Component.translatable(
                        "gui.neoecoae.crafting_interface.preview.search." + (output ? "output" : "inputs") + ".tooltip")
                        .getString()));
    }

    /** Draw the continuous grid in the viewport pass, after MUI's sibling background pass. */
    private static final class Preview extends ParentWidget<Preview> implements IViewport {

        Preview(NativePatternInterfaceSession session) {
            background(IDrawable.EMPTY).disableHoverBackground();
            onUpdateListener(widget -> {
                session.matchClientSearch();
                session.flushViewport();
            });
        }

        @Override
        @SideOnly(Side.CLIENT)
        public void preDraw(ModularGuiContext context, boolean transformed) {
            if (transformed) return;
            // The fixed outline belongs to the panel artwork, not the scrolling contents.
            Stencil.apply(1, 1, PREVIEW_WIDTH - 2, PREVIEW_HEIGHT - 2, context);
            for (int row = 0; row < ROWS; row++) NativeUiDraw.sprite(
                "neoecoae:textures/guis/pattern_manager.png",
                7,
                170,
                PREVIEW_WIDTH,
                CELL,
                0,
                row * CELL,
                PREVIEW_WIDTH,
                CELL);
        }

        @Override
        @SideOnly(Side.CLIENT)
        public void postDraw(ModularGuiContext context, boolean transformed) {
            if (!transformed) Stencil.remove();
        }
    }

    private static final class OperationIndicator extends Widget<OperationIndicator> {

        OperationIndicator(NativePatternInterfaceSession session) {
            background(IDrawable.EMPTY).disableHoverBackground();
            tooltipDynamic(
                lines -> lines.add(
                    Component.translatable("gui.neoecoae.storage_interface.network")
                        .append(": ")
                        .append(
                            Component.translatable(
                                session.state()
                                    .getBoolean("online") ? "gui.neoecoae.storage_interface.connected"
                                        : "gui.neoecoae.storage_interface.disconnected"))
                        .getString()));
            onUpdateListener(widget -> widget.markTooltipDirty());
        }

        @Override
        @SideOnly(Side.CLIENT)
        public void draw(ModularGuiContext context, WidgetThemeEntry<?> theme) {
            boolean hovered = isHovering();
            NativeUiDraw.sprite(
                "neoecoae:textures/guis/crafting_widgets.png",
                8,
                hovered ? 142 : 129,
                10,
                hovered ? 11 : 12,
                0,
                hovered ? 1 : 0,
                10,
                hovered ? 11 : 12);
        }
    }

    private static final class Pattern extends cn.dancingsnow.neoecoae.platform.ui.NativeSlotButton<Pattern> {

        private final NativePatternInterfaceSession session;
        private final int index;

        Pattern(NativePatternInterfaceSession session, int index) {
            this.session = session;
            this.index = index;
            background(IDrawable.EMPTY);
            hoverBackground(IDrawable.EMPTY);
            onMousePressed(button -> {
                if (button != 0 && button != 1) return false;
                int token = session.entry(index)
                    .getInt("token");
                var cursor = net.minecraft.client.Minecraft.getMinecraft().thePlayer.inventory.getItemStack();
                if (!ItemStacks.isEmpty(cursor)) {
                    // Holding a pattern: right click swaps it with this cell, left click fills this cell when empty
                    // and otherwise the first free slot on any bus.
                    if (button == 1 && token != 0) session.action(NativePatternInterfaceSession.ACTION_REPLACE, token);
                    else if (token != 0 && ItemStacks.isEmpty(session.pattern(index))) session.action(1, token);
                    else session.action(NativePatternInterfaceSession.ACTION_INSERT_CARRIED, 0);
                    return true;
                }
                if (token == 0) return false;
                session.action(Interactable.hasShiftDown() ? 2 : 1, token);
                return true;
            });
            onMouseScrolled((direction, amount) -> {
                session.scrollTo(session.viewOffset() + (direction.modifier > 0 ? -1 : 1));
                return true;
            });
            tooltipDynamic(lines -> {
                var entry = session.entry(index);
                var stack = session.pattern(index);
                if (!ItemStacks.isEmpty(stack)) lines.addFromItem(stack);
                if (entry.getInt("token") != 0) {
                    var source = BlockPos.of(entry.getLong("bus"));
                    lines.add(
                        Component
                            .translatable(
                                "gui.neoecoae.crafting_interface.preview.source",
                                source.getX(),
                                source.getY(),
                                source.getZ(),
                                entry.getInt("slot") + 1)
                            .getString());
                }
            });
            // Rebuilding an encoded pattern's tooltip decodes the pattern; only do it when the page actually changed.
            onUpdateListener(widget -> {
                // Rebuild when the cell shows another pattern; item tooltips may also expand while Shift is held.
                var shown = session.pattern(index);
                boolean shift = Interactable.hasShiftDown();
                if (shown != tooltipSnapshot || shift != tooltipShift) {
                    tooltipSnapshot = shown;
                    tooltipShift = shift;
                    widget.markTooltipDirty();
                }
            });
        }

        private Object tooltipSnapshot;
        private boolean tooltipShift;

        @Override
        @SideOnly(Side.CLIENT)
        public void draw(ModularGuiContext context, WidgetThemeEntry<?> theme) {
            var stack = session.display(index);
            if (ItemStacks.isEmpty(stack)) return;
            NativeUiDraw.item(stack, 1, 1, context.getCurrentDrawingZ());
            if (session.state()
                .getBoolean("searching")) {
                GuiDraw.drawRect(0, 0, CELL, 1, 0xffffd95a);
                GuiDraw.drawRect(0, CELL - 1, CELL, 1, 0xffffd95a);
                GuiDraw.drawRect(0, 0, 1, CELL, 0xffffd95a);
                GuiDraw.drawRect(CELL - 1, 0, 1, CELL, 0xffffd95a);
            }
        }
    }

    private static final class Scrollbar extends ButtonWidget<Scrollbar> {

        private final NativePatternInterfaceSession session;
        private float dragStartY;
        private int dragStartOffset;

        Scrollbar(NativePatternInterfaceSession session) {
            this.session = session;
            background(NativePageLayout.texture("neoecoae:textures/guis/pattern_manager.png", 178, 31, 6, 108, 1, 1));
            NativeUiStyle.plainHover(this);
            onMouseScrolled((direction, amount) -> {
                session.scrollTo(session.viewOffset() + (direction.modifier > 0 ? -1 : 1));
                return true;
            });
        }

        private void drag() {
            int max = session.maxOffset();
            if (max > 0) session
                .scrollTo(dragStartOffset + Math.round((getContext().getMouseY() - dragStartY) * max / THUMB_TRAVEL));
        }

        @Override
        public Result onMousePressed(int button) {
            int max = session.maxOffset();
            if (button != 0 || max == 0) return Result.IGNORE;
            float mouseY = getContext().getMouseY() - 1;
            dragStartOffset = session.viewOffset();
            int thumbY = dragStartOffset * THUMB_TRAVEL / max;
            if (mouseY < thumbY || mouseY >= thumbY + THUMB_HEIGHT) {
                dragStartOffset = Math
                    .max(0, Math.min(max, Math.round((mouseY - THUMB_HEIGHT / 2f) * max / THUMB_TRAVEL)));
                session.scrollTo(dragStartOffset);
            }
            // Use the initial row plus pointer displacement, avoiding rounding jumps on long lists.
            dragStartY = getContext().getMouseY();
            return Result.SUCCESS;
        }

        @Override
        public void onMouseDrag(int button, long elapsed) {
            if (button == 0) drag();
        }

        @Override
        @SideOnly(Side.CLIENT)
        public void draw(ModularGuiContext context, WidgetThemeEntry<?> theme) {
            int max = session.maxOffset();
            int y = max == 0 ? 1 : 1 + session.viewOffset() * THUMB_TRAVEL / max;
            NativeUiDraw.sprite(
                "neoecoae:textures/gui/vendor/ae2/sprites/big_scroller" + (max == 0 ? "_disabled" : "") + ".png",
                0,
                0,
                12,
                15,
                1,
                y,
                12,
                15);
        }
    }
}
