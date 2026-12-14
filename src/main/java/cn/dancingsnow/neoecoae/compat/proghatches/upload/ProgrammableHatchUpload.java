package cn.dancingsnow.neoecoae.compat.proghatches.upload;

import java.lang.reflect.Method;
import java.util.Optional;

import net.minecraft.item.ItemStack;

import cpw.mods.fml.common.Loader;

/**
 * Programmable Hatches support, accessed reflectively so the mod stays optional. Its programming circuit wraps the
 * item a cover writes (an integrated circuit or a mold); an empty wrapper is a reset marker, not an ingredient.
 */
public final class ProgrammableHatchUpload {

    private static final String HATCH_CLASS = "reobf.proghatches.gt.metatileentity.PatternDualInputHatch";
    private static final String MAPPING_CLASS = HATCH_CLASS + "InventoryMappingSlave";
    private static final String INPUT_CLASS = "reobf.proghatches.gt.metatileentity.DualInputHatch";
    private static final String COVER_CLASS = "reobf.proghatches.gt.cover.ProgrammingCover";
    private static final String CIRCUIT_CLASS = "reobf.proghatches.item.ItemProgrammingCircuit";
    private static volatile boolean lookedUp;
    private static Class<?> circuitType;
    private static Method getCircuit;

    private ProgrammableHatchUpload() {}

    public static boolean isHatch(Object host) {
        return isAvailable() && (extendsClass(host, HATCH_CLASS) || extendsClass(host, MAPPING_CLASS));
    }

    /** The ME mapping keeps its own patterns but forwards processing to its current master. */
    public static Object routingInput(Object host) {
        if (!isAvailable() || !extendsClass(host, MAPPING_CLASS)) return host;
        try {
            Object master = host.getClass()
                .getMethod("getMaster")
                .invoke(host);
            return isProgrammingInput(master) ? master : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** Ordinary and buffered programming input hatches also program circuits delivered by an ME interface. */
    public static boolean isProgrammingInput(Object host) {
        return isAvailable() && extendsClass(host, INPUT_CLASS);
    }

    public static boolean isCover(Object cover) {
        return isAvailable() && extendsClass(cover, COVER_CLASS);
    }

    public static boolean isAvailable() {
        return Loader.isModLoaded("programmablehatches");
    }

    public static boolean isProgrammingCircuit(ItemStack stack) {
        if (stack == null || stack.getItem() == null || !isAvailable()) return false;
        lookup();
        return circuitType != null && circuitType.isInstance(stack.getItem());
    }

    /** The item carried by a programming circuit, including molds; null for an empty reset marker. */
    public static ItemStack unwrap(ItemStack stack) {
        if (!isProgrammingCircuit(stack) || getCircuit == null) return null;
        try {
            Object result = getCircuit.invoke(null, stack);
            if (result instanceof Optional) result = ((Optional<?>) result).orElse(null);
            return result instanceof ItemStack ? ((ItemStack) result).copy() : null;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean extendsClass(Object value, String name) {
        for (Class<?> type = value == null ? null : value.getClass(); type != null; type = type.getSuperclass())
            if (name.equals(type.getName())) return true;
        return false;
    }

    private static void lookup() {
        if (lookedUp) return;
        synchronized (ProgrammableHatchUpload.class) {
            if (lookedUp) return;
            try {
                circuitType = Class.forName(CIRCUIT_CLASS);
                getCircuit = circuitType.getMethod("getCircuit", ItemStack.class);
            } catch (ReflectiveOperationException | LinkageError absent) {
                circuitType = null;
                getCircuit = null;
            }
            lookedUp = true;
        }
    }
}
