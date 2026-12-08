package cn.dancingsnow.neoecoae.compat.proghatches;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Predicate;

import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.common.util.ForgeDirection;

import appeng.api.networking.crafting.ICraftingMedium;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.parts.IPartHost;
import cn.dancingsnow.neoecoae.api.me.provider.ECOIndeterminateBatchException;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.NativePatternDetails;
import cn.dancingsnow.neoecoae.platform.gt.NativeGregTech;

/**
 * Optional native contracts (counted and instant circuits, single-copy targets); no Programmable Hatches classes are
 * linked when
 * the mod is absent.
 */
public final class ProgrammableHatchCrafting {

    private static final String META = "reobf.proghatches.gt.metatileentity.";
    private static final String SMALL_CIRCUIT = META + "ProgrammingCircuitProvider";
    private static final String LARGE_CIRCUIT = META + "multi.LargeProgrammingCircuitProvider";
    private static final String CIRCUIT_PATTERN = SMALL_CIRCUIT + "$CircuitProviderPatternDetial";
    private static final String INSTANT = "reobf.proghatches.eucrafting.IInstantCompletable";
    private static final String MULTIPLIER = META + "PatternDualInputHatch$DA";
    private static final ClassValue<DispatchAccess> DISPATCH = new ClassValue<>() {

        @Override
        protected DispatchAccess computeValue(Class<?> type) {
            boolean small = isType(type, SMALL_CIRCUIT);
            boolean large = isType(type, LARGE_CIRCUIT);
            return new DispatchAccess(
                hasInterface(type, INSTANT) ? method(type, "complete", void.class) : null,
                large ? method(type, "instant", boolean.class) : null,
                small || large
                    ? method(
                        type,
                        "pushPatternMulti",
                        int[].class,
                        ICraftingPatternDetails.class,
                        InventoryCrafting.class,
                        int.class)
                    : null,
                small);
        }
    };
    private static final ClassValue<MultiplierFields> MULTIPLIERS = new ClassValue<>() {

        @Override
        protected MultiplierFields computeValue(Class<?> type) {
            if (!MULTIPLIER.equals(type.getName())) return new MultiplierFields(null, null);
            try {
                Field pattern = type.getDeclaredField("p");
                Field multiplier = type.getDeclaredField("m");
                pattern.setAccessible(true);
                multiplier.setAccessible(true);
                return new MultiplierFields(pattern, multiplier);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return new MultiplierFields(null, null);
            }
        }
    };

    private ProgrammableHatchCrafting() {}

    public static boolean isCircuitPattern(ICraftingPatternDetails pattern) {
        return isType(pattern.getClass(), CIRCUIT_PATTERN);
    }

    /** Only the circuit providers count empty-table crafts. Other empty-input patterns are not scalable. */
    public static boolean supportsCircuitBatch(ICraftingMedium medium, NativePatternDetails published) {
        if (!isCircuitPattern(published.nativeDetails())) return false;
        var access = DISPATCH.get(medium.getClass());
        var outputs = published.getOutputs();
        // T0/T1 set the emitted stack size to the copy count; the large provider multiplies its output size.
        return access.batch() != null && published.getInputs().length == 0
            && outputs.size() == 1
            && (!access.small() || outputs.get(0)
                .amount() == 1L);
    }

    public static int pushCircuitBatch(ICraftingMedium medium, ICraftingPatternDetails pattern, InventoryCrafting table,
        int offered) {
        try {
            int[] receipt = (int[]) DISPATCH.get(medium.getClass())
                .batch()
                .invoke(medium, pattern, table, offered);
            if (receipt != null && (receipt.length == 1 || receipt.length == 2 && receipt[0] == receipt[1])
                && receipt[0] >= 0
                && receipt[0] <= offered) return receipt[0];
            throw new ECOIndeterminateBatchException("Invalid programming circuit batch receipt", null);
        } catch (ReflectiveOperationException failure) {
            throw new ECOIndeterminateBatchException("Programming circuit batch ownership is uncertain", failure);
        }
    }

    public static boolean canDeliverCircuitInstantly(ICraftingMedium medium, ICraftingPatternDetails pattern) {
        if (!isCircuitPattern(pattern)) return false;
        Method instant = DISPATCH.get(medium.getClass())
            .instant();
        if (instant == null) return false;
        try {
            if (!Boolean.TRUE.equals(instant.invoke(medium))) return false;
        } catch (ReflectiveOperationException unavailable) {
            return false;
        }
        return NativeGregTech.isActiveMachine(medium);
    }

    public static void completeAcceptedPush(ICraftingMedium medium) {
        Method complete = DISPATCH.get(medium.getClass())
            .complete();
        if (complete == null) return;
        try {
            complete.invoke(medium);
        } catch (ReflectiveOperationException ignored) {}
    }

    public static boolean requiresSingleCopy(TileEntity target, ForgeDirection face) {
        if (target == null) return false;
        if (isType(target.getClass(), "reobf.proghatches.ae.TileRequestTunnel")) return true;
        if (target instanceof IPartHost host) {
            var part = host.getPart(face);
            if (part != null && isType(part.getClass(), "reobf.proghatches.ae.part2.PartRequestTunnel")) return true;
        }
        Object meta = NativeGregTech.metaTile(target);
        return meta != null && isType(meta.getClass(), META + "BufferedDualInputHatch");
    }

    private static boolean isType(Class<?> type, String name) {
        for (; type != null; type = type.getSuperclass()) if (name.equals(type.getName())) return true;
        return false;
    }

    private static boolean hasInterface(Class<?> type, String name) {
        if (type == null) return false;
        if (name.equals(type.getName())) return true;
        for (Class<?> implemented : type.getInterfaces()) if (hasInterface(implemented, name)) return true;
        return hasInterface(type.getSuperclass(), name);
    }

    private static Method method(Class<?> type, String name, Class<?> result, Class<?>... parameters) {
        try {
            Method method = type.getMethod(name, parameters);
            return result == null || method.getReturnType() == result ? method : null;
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return null;
        }
    }

    /** Applies ordinary processing exclusions to the pattern and every known multiplier delegate. */
    public static boolean supportsScaledProcessingPattern(ICraftingPatternDetails pattern,
        Predicate<ICraftingPatternDetails> acceptsPattern) {
        try {
            for (int depth = 0; depth < 128; depth++) {
                if (!acceptsPattern.test(pattern)) return false;
                if (!MULTIPLIER.equals(
                    pattern.getClass()
                        .getName()))
                    return true;
                MultiplierFields fields = MULTIPLIERS.get(pattern.getClass());
                if (fields.pattern() == null || fields.multiplier()
                    .getInt(pattern) <= 0) return false;
                Object delegate = fields.pattern()
                    .get(pattern);
                if (!(delegate instanceof ICraftingPatternDetails)) return false;
                pattern = (ICraftingPatternDetails) delegate;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
        return false;
    }

    @com.github.bsideup.jabel.Desugar
    private record MultiplierFields(Field pattern, Field multiplier) {}

    @com.github.bsideup.jabel.Desugar
    private record DispatchAccess(Method complete, Method instant, Method batch, boolean small) {}
}
