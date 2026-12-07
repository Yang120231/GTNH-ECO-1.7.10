package cn.dancingsnow.neoecoae.client.render.model;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import javax.imageio.ImageIO;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.util.ResourceLocation;

/**
 * Runtime-composited {@link TextureAtlasSprite} that merges a base texture and one or more coplanar
 * light/layer overlay textures in memory during texture atlas stitching, so the mod JAR never needs
 * to ship duplicate pre-merged PNGs.
 */
public final class PbrCompositeSprite extends TextureAtlasSprite {

    private final PbrMergedTextures.CompositeSpec spec;

    public PbrCompositeSprite(String iconName, PbrMergedTextures.CompositeSpec spec) {
        super(iconName);
        this.spec = spec;
    }

    @Override
    public boolean hasCustomLoader(IResourceManager manager, ResourceLocation location) {
        return true;
    }

    @Override
    public boolean load(IResourceManager manager, ResourceLocation location) {
        try {
            LoadedTexture base = loadSource(manager, spec.baseTexture);
            if (base == null) return true;

            int bw = base.image.getWidth();
            int bh = base.image.getHeight();
            boolean baseAnim = base.animation != null && bh > bw && (bh % bw == 0);
            int baseFrames = baseAnim ? (bh / bw) : 1;

            int totalFrames = baseFrames;
            AnimationMetadataSection chosenAnim = baseAnim ? base.animation : null;

            int ovCount = spec.overlayTextures.size();
            LoadedTexture[] overlays = new LoadedTexture[ovCount];
            int[] ovFrames = new int[ovCount];
            for (int i = 0; i < ovCount; i++) {
                LoadedTexture ov = loadSource(manager, spec.overlayTextures.get(i));
                if (ov == null || ov.image.getWidth() != bw) return true;
                overlays[i] = ov;
                int oh = ov.image.getHeight();
                boolean oAnim = ov.animation != null && oh > bw && (oh % bw == 0);
                ovFrames[i] = oAnim ? (oh / bw) : 1;
                if (ovFrames[i] > totalFrames) {
                    totalFrames = ovFrames[i];
                    chosenAnim = ov.animation;
                }
            }

            BufferedImage composed = new BufferedImage(bw, bw * totalFrames, BufferedImage.TYPE_INT_ARGB);
            Graphics2D outG = composed.createGraphics();
            try {
                for (int fi = 0; fi < totalFrames; fi++) {
                    int bf = fi % baseFrames;
                    BufferedImage frame = new BufferedImage(bw, bw, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D fg = frame.createGraphics();
                    try {
                        fg.drawImage(base.image, 0, 0, bw, bw, 0, bf * bw, bw, (bf + 1) * bw, null);
                        for (int oi = 0; oi < ovCount; oi++) {
                            int of = fi % ovFrames[oi];
                            BufferedImage ovFrame = new BufferedImage(bw, bw, BufferedImage.TYPE_INT_ARGB);
                            Graphics2D og = ovFrame.createGraphics();
                            try {
                                og.drawImage(overlays[oi].image, 0, 0, bw, bw, 0, of * bw, bw, (of + 1) * bw, null);
                            } finally {
                                og.dispose();
                            }
                            applyRotations(ovFrame, spec.overlayTextures.get(oi), spec.rotations, bw);
                            fg.drawImage(ovFrame, 0, 0, null);
                        }
                    } finally {
                        fg.dispose();
                    }
                    outG.drawImage(frame, 0, fi * bw, null);
                }
            } finally {
                outG.dispose();
            }

            Minecraft mc = Minecraft.getMinecraft();
            int mipLevels = mc != null && mc.gameSettings != null ? mc.gameSettings.mipmapLevels : 0;
            boolean aniso = mc != null && mc.gameSettings != null && mc.gameSettings.anisotropicFiltering > 1.0F;
            BufferedImage[] mipImages = new BufferedImage[1 + Math.max(0, mipLevels)];
            mipImages[0] = composed;
            this.loadSprite(mipImages, chosenAnim, aniso);
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static void applyRotations(BufferedImage ovFrame, String overlayTex,
        List<PbrMergedTextures.UvRotation> rotations, int size) {
        if (rotations == null || rotations.isEmpty()) return;
        for (PbrMergedTextures.UvRotation r : rotations) {
            if (!overlayTex.equals(r.overlayTexture) || r.degrees == 0) continue;
            int x0 = clamp((int) Math.round(r.minU * size / 16.0D), 0, size);
            int y0 = clamp((int) Math.round(r.minV * size / 16.0D), 0, size);
            int x1 = clamp((int) Math.round(r.maxU * size / 16.0D), 0, size);
            int y1 = clamp((int) Math.round(r.maxV * size / 16.0D), 0, size);
            int pw = x1 - x0;
            int ph = y1 - y0;
            if (pw <= 0 || ph <= 0) continue;
            int[] src = ovFrame.getRGB(x0, y0, pw, ph, null, 0, pw);
            if (r.degrees == 180) {
                int[] dst = new int[pw * ph];
                for (int y = 0; y < ph; y++) {
                    for (int x = 0; x < pw; x++) {
                        dst[(ph - 1 - y) * pw + (pw - 1 - x)] = src[y * pw + x];
                    }
                }
                ovFrame.setRGB(x0, y0, pw, ph, dst, 0, pw);
            } else if ((r.degrees == 90 || r.degrees == 270) && pw == ph) {
                int[] dst = new int[pw * ph];
                for (int y = 0; y < ph; y++) {
                    for (int x = 0; x < pw; x++) {
                        int dx = r.degrees == 90 ? (ph - 1 - y) : y;
                        int dy = r.degrees == 90 ? x : (pw - 1 - x);
                        dst[dy * pw + dx] = src[y * pw + x];
                    }
                }
                ovFrame.setRGB(x0, y0, pw, ph, dst, 0, pw);
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static LoadedTexture loadSource(IResourceManager manager, String textureId) {
        String[] candidates = PbrMergedTextures.toResourcePaths(textureId, ".png");
        String domain = PbrMergedTextures.extractDomain(textureId);
        for (String path : candidates) {
            try {
                IResource res = manager.getResource(new ResourceLocation(domain, path));
                if (res == null) continue;
                try (InputStream in = res.getInputStream()) {
                    BufferedImage img = ImageIO.read(in);
                    if (img == null) continue;
                    AnimationMetadataSection anim = null;
                    try {
                        anim = (AnimationMetadataSection) res.getMetadata("animation");
                    } catch (Exception ignored) {}
                    return new LoadedTexture(img, anim);
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    private static final class LoadedTexture {

        final BufferedImage image;
        final AnimationMetadataSection animation;

        LoadedTexture(BufferedImage image, AnimationMetadataSection animation) {
            this.image = image;
            this.animation = animation;
        }
    }
}
