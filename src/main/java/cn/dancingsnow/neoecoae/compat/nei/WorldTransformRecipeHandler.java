package cn.dancingsnow.neoecoae.compat.nei;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Stream;

import net.minecraft.client.Minecraft;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.StatCollector;
import net.minecraftforge.fluids.FluidRegistry;

import org.lwjgl.opengl.GL11;

import cn.dancingsnow.neoecoae.platform.recipe.NativeTransformRecipe;
import cn.dancingsnow.neoecoae.platform.recipe.WorldTransformRecipes;
import codechicken.lib.gui.GuiDraw;
import codechicken.nei.NEIServerUtils;
import codechicken.nei.PositionedStack;
import codechicken.nei.recipe.TemplateRecipeHandler;

/** Show the transformations installed by the active recipe profile, with the trigger outside the ingredient list. */
public final class WorldTransformRecipeHandler extends TemplateRecipeHandler {

    static final int HEIGHT = 48;

    enum Kind {
        EXPLOSION("neoecoae.transform.explosion"),
        WATER("neoecoae.transform.water");

        private final String id;

        Kind(String id) {
            this.id = id;
        }

        String id() {
            return id;
        }

        ItemStack icon() {
            return this == EXPLOSION ? new ItemStack(Blocks.tnt) : new ItemStack(Items.water_bucket);
        }

        private boolean matches(NativeTransformRecipe recipe) {
            return this == EXPLOSION ? recipe.explosion() : recipe.inFluid(FluidRegistry.WATER);
        }

        Stream<NativeTransformRecipe> recipes() {
            return WorldTransformRecipes.getAll().values().stream().filter(this::matches);
        }
    }

    static EnumSet<Kind> installedKinds() {
        var kinds = EnumSet.noneOf(Kind.class);
        for (var kind : Kind.values()) {
            if (kind.recipes().findAny().isPresent()) {
                kinds.add(kind);
            }
        }
        return kinds;
    }

    private final Kind kind;

    WorldTransformRecipeHandler(Kind kind) {
        this.kind = kind;
        transferRects.add(new RecipeTransferRect(new Rectangle(87, 9, 22, 16), kind.id()));
    }

    @Override
    public TemplateRecipeHandler newInstance() {
        return new WorldTransformRecipeHandler(kind);
    }

    @Override
    public String getHandlerId() {
        return kind.id();
    }

    @Override
    public String getRecipeName() {
        return StatCollector.translateToLocal(kind.id());
    }

    @Override
    public String getGuiTexture() {
        return "minecraft:textures/gui/container/crafting_table.png";
    }

    @Override
    public int getRecipeHeight(int recipe) {
        return HEIGHT;
    }

    @Override
    public void loadCraftingRecipes(String outputId, Object... results) {
        if (kind.id().equals(outputId) || "all".equals(outputId)) {
            kind.recipes().map(DisplayRecipe::new).forEach(arecipes::add);
        } else {
            super.loadCraftingRecipes(outputId, results);
        }
    }

    @Override
    public void loadCraftingRecipes(ItemStack result) {
        kind.recipes()
                .filter(recipe -> NEIServerUtils.areStacksSameTypeCrafting(recipe.result(), result))
                .map(DisplayRecipe::new)
                .forEach(arecipes::add);
    }

    @Override
    public void loadUsageRecipes(ItemStack ingredient) {
        kind.recipes()
                .filter(recipe -> recipe.ingredients().stream().anyMatch(input -> input.test(ingredient)))
                .forEach(recipe -> {
                    var display = new DisplayRecipe(recipe);
                    display.setIngredientPermutation(display.getIngredients(), ingredient);
                    arecipes.add(display);
                });
    }

    @Override
    public void drawBackground(int recipe) {
        GL11.glColor4f(1, 1, 1, 1);
        GuiDraw.changeTexture(getGuiTexture());
        for (var input : getIngredientStacks(recipe)) {
            GuiDraw.drawTexturedModalRect(input.relx - 1, input.rely - 1, 29, 16, 18, 18);
        }
        GuiDraw.drawTexturedModalRect(87, 4, 90, 30, 55, 26);
    }

    @Override
    public void drawExtras(int recipe) {
        String hint = StatCollector.translateToLocal(kind.id() + ".hint");
        var font = Minecraft.getMinecraft().fontRenderer;
        font.drawString(hint, (150 - font.getStringWidth(hint)) / 2, 34, 0x404040);
    }

    private final class DisplayRecipe extends CachedRecipe {
        private final List<PositionedStack> inputs = new ArrayList<>();
        private final PositionedStack result;

        DisplayRecipe(NativeTransformRecipe recipe) {
            int x = 46 - recipe.ingredients().size() * 9;
            for (var ingredient : recipe.ingredients()) {
                var stack = new PositionedStack(ingredient.examples(), x, 9);
                stack.setMaxSize(1);
                inputs.add(stack);
                x += 18;
            }
            result = new PositionedStack(recipe.result(), 121, 9);
        }

        @Override
        public List<PositionedStack> getIngredients() {
            return inputs;
        }

        @Override
        public PositionedStack getResult() {
            return result;
        }
    }
}
