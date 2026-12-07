package cn.dancingsnow.neoecoae.client.render.model;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.IIcon;
import net.minecraft.util.ResourceLocation;

/**
 * Runtime bridge that synthesizes a single merged opaque {@link PbrCompositeSprite} in memory from
 * existing base + coplanar light-overlay textures whenever a LabPBR specular map ({@code _s.png})
 * is supplied by active resource packs. The mod JAR ships only one set of textures; without PBR or
 * shaders, rendering falls back cleanly to the original base plus full-bright overlay quad.
 */
public final class PbrMergedTextures {

    private static final long SHADER_CHECK_INTERVAL_MS = 250L;

    private static final Map<String, CompositeSpec> SPECS = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> SPECULAR_CACHE = new ConcurrentHashMap<>();

    private static volatile boolean shaderReflectionInit;
    private static volatile Method irisApiGetInstance;
    private static volatile Method irisApiIsShaderPackInUse;
    private static volatile Method irisGetCurrentPack;
    private static volatile Field optifineShaderPackLoaded;

    private static volatile long lastShaderCheckMs;
    private static volatile boolean cachedShaderActive;

    private PbrMergedTextures() {}

    public static boolean isOverlayTexture(String texture) {
        if (texture == null) return false;
        int slash = texture.lastIndexOf('/');
        String base = slash >= 0 ? texture.substring(slash + 1) : texture;
        return base.contains("_light") || base.contains("_layer_");
    }

    public static boolean isExcludedBase(String texture) {
        return texture == null || !texture.startsWith("neoecoae:block/") || texture.contains("drive_cells/");
    }

    /**
     * Build a deterministic virtual texture ID (e.g. {@code neoecoae:block/pbr_merged/...}) and record
     * its composition recipe for runtime sprite synthesis.
     */
    public static String defineComposite(String baseTexture, Set<String> overlayTextures, List<UvRotation> rotations) {
        if (isExcludedBase(baseTexture) || overlayTextures == null || overlayTextures.isEmpty()) return null;
        List<String> sorted = new ArrayList<>(overlayTextures);
        sorted.sort((a, b) -> {
            int la = a.contains("_layer_") ? 0 : 1;
            int lb = b.contains("_layer_") ? 0 : 1;
            if (la != lb) return Integer.compare(la, lb);
            return a.compareTo(b);
        });
        String baseRel = baseTexture.substring("neoecoae:block/".length());
        StringBuilder suffix = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) suffix.append("__");
            String ov = sorted.get(i);
            int slash = ov.lastIndexOf('/');
            suffix.append(slash >= 0 ? ov.substring(slash + 1) : ov);
        }
        String mergedId = "neoecoae:block/pbr_merged/" + baseRel + "__" + suffix;
        List<UvRotation> rotCopy = rotations == null || rotations.isEmpty() ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(rotations));
        SPECS.putIfAbsent(mergedId, new CompositeSpec(baseTexture, Collections.unmodifiableList(sorted), rotCopy));
        return mergedId;
    }

    /**
     * Register a runtime-composited sprite on {@link TextureMap} only when active resource packs
     * actually provide a LabPBR specular map ({@code _s.png}) for this merged texture.
     */
    public static IIcon registerIfPbrPresent(String mergedTexture, IIconRegister register) {
        if (mergedTexture == null || !(register instanceof TextureMap)) return null;
        if (!hasPbrSpecular(mergedTexture)) return null;
        CompositeSpec spec = SPECS.get(mergedTexture);
        if (spec == null) return null;
        TextureMap map = (TextureMap) register;
        String iconName = mergedTexture.replace(":block/", ":");
        TextureAtlasSprite existing = map.getTextureExtry(iconName);
        if (existing != null) return existing;
        PbrCompositeSprite sprite = new PbrCompositeSprite(iconName, spec);
        return map.setTextureEntry(iconName, sprite) ? sprite : map.getTextureExtry(iconName);
    }

    public static void invalidateResourceCache() {
        SPECULAR_CACHE.clear();
        lastShaderCheckMs = 0L;
    }

    public static boolean shouldUseMerged(String mergedTexture) {
        if (mergedTexture == null) return false;
        if (!isShaderPackActive()) return false;
        return hasPbrSpecular(mergedTexture);
    }

    public static boolean hasPbrSpecular(String mergedTexture) {
        if (mergedTexture == null) return false;
        Boolean cached = SPECULAR_CACHE.get(mergedTexture);
        if (cached != null) return cached;
        boolean present = probeSpecularResource(mergedTexture);
        SPECULAR_CACHE.put(mergedTexture, present);
        return present;
    }

    static String extractDomain(String textureId) {
        int colon = textureId.indexOf(':');
        return colon >= 0 ? textureId.substring(0, colon) : "minecraft";
    }

    static String[] toResourcePaths(String textureId, String suffix) {
        int colon = textureId.indexOf(':');
        String path = colon >= 0 ? textureId.substring(colon + 1) : textureId;
        if (path.startsWith("block/")) path = path.substring("block/".length());
        else if (path.startsWith("blocks/")) path = path.substring("blocks/".length());
        return new String[] { "textures/blocks/" + path + suffix, "textures/block/" + path + suffix };
    }

    private static boolean probeSpecularResource(String textureId) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null) return false;
        IResourceManager manager = mc.getResourceManager();
        if (manager == null) return false;

        String domain = extractDomain(textureId);
        for (String candidate : toResourcePaths(textureId, "_s.png")) {
            try {
                IResource res = manager.getResource(new ResourceLocation(domain, candidate));
                if (res != null) {
                    InputStream in = res.getInputStream();
                    if (in != null) in.close();
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    public static boolean isShaderPackActive() {
        long now = System.currentTimeMillis();
        if (now - lastShaderCheckMs < SHADER_CHECK_INTERVAL_MS) {
            return cachedShaderActive;
        }
        lastShaderCheckMs = now;
        cachedShaderActive = queryShaderPackActive();
        return cachedShaderActive;
    }

    private static boolean queryShaderPackActive() {
        initShaderReflection();
        try {
            if (irisApiGetInstance != null && irisApiIsShaderPackInUse != null) {
                Object api = irisApiGetInstance.invoke(null);
                if (api != null) {
                    Object result = irisApiIsShaderPackInUse.invoke(api);
                    if (result instanceof Boolean) return (Boolean) result;
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (irisGetCurrentPack != null) {
                Object pack = irisGetCurrentPack.invoke(null);
                if (pack instanceof Optional) return ((Optional<?>) pack).isPresent();
            }
        } catch (Throwable ignored) {}
        try {
            if (optifineShaderPackLoaded != null) {
                return optifineShaderPackLoaded.getBoolean(null);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void initShaderReflection() {
        if (shaderReflectionInit) return;
        shaderReflectionInit = true;
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            irisApiGetInstance = apiClass.getMethod("getInstance");
            irisApiIsShaderPackInUse = apiClass.getMethod("isShaderPackInUse");
        } catch (Throwable ignored) {}
        try {
            Class<?> irisClass = Class.forName("net.coderbot.iris.Iris");
            irisGetCurrentPack = irisClass.getMethod("getCurrentPack");
        } catch (Throwable ignored) {}
        try {
            Class<?> shadersClass = Class.forName("shadersmod.client.Shaders");
            Field f = shadersClass.getDeclaredField("shaderPackLoaded");
            f.setAccessible(true);
            optifineShaderPackLoaded = f;
        } catch (Throwable ignored) {}
    }

    static final class CompositeSpec {

        final String baseTexture;
        final List<String> overlayTextures;
        final List<UvRotation> rotations;

        CompositeSpec(String baseTexture, List<String> overlayTextures, List<UvRotation> rotations) {
            this.baseTexture = baseTexture;
            this.overlayTextures = overlayTextures;
            this.rotations = rotations;
        }
    }

    static final class UvRotation {

        final String overlayTexture;
        final double minU;
        final double minV;
        final double maxU;
        final double maxV;
        final int degrees;

        UvRotation(String overlayTexture, double minU, double minV, double maxU, double maxV, int degrees) {
            this.overlayTexture = overlayTexture;
            this.minU = minU;
            this.minV = minV;
            this.maxU = maxU;
            this.maxV = maxV;
            this.degrees = degrees;
        }
    }
}
