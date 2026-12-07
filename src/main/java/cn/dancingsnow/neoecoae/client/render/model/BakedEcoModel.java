package cn.dancingsnow.neoecoae.client.render.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraftforge.common.util.ForgeDirection;

public class BakedEcoModel {

    private static final double BOUNDARY_EPSILON = 0.0001D;

    private final Map<ModelFacing, List<BakedQuad>> quads = new EnumMap<>(ModelFacing.class);
    private final Map<ModelFacing, List<BakedQuad>> cutoutQuads = new EnumMap<>(ModelFacing.class);
    private final Map<ModelFacing, List<BakedQuad>> translucentQuads = new EnumMap<>(ModelFacing.class);

    public BakedEcoModel(ModernModel source) {
        this(source, 0.0D, 0.0D, 0.0D);
    }

    private BakedEcoModel(ModernModel source, double offsetX, double offsetY, double offsetZ) {
        this(source, offsetX, offsetY, offsetZ, true);
    }

    private BakedEcoModel(ModernModel source, double offsetX, double offsetY, double offsetZ,
        boolean modelBoundsAreWorldBoundary) {
        for (ModelFacing facing : ModelFacing.values()) {
            putQuads(
                facing,
                bakeFacing(
                    source,
                    facing,
                    offsetX,
                    offsetY,
                    offsetZ,
                    modelBoundsAreWorldBoundary,
                    IdentityTransform.INSTANCE));
        }
    }

    public static BakedEcoModel offsetSubModel(ModernModel source, double offsetX, double offsetY, double offsetZ) {
        return new BakedEcoModel(source, offsetX, offsetY, offsetZ, false);
    }

    public static BakedEcoModel transformedSubModel(ModernModel source, VertexTransform transform) {
        BakedEcoModel model = new BakedEcoModel();
        for (ModelFacing facing : ModelFacing.values()) {
            model.putQuads(facing, bakeRawFacing(source, facing, transform));
        }
        return model;
    }

    private BakedEcoModel() {}

    public List<BakedQuad> getQuads(ModelFacing facing) {
        return this.quads.get(facing);
    }

    public List<BakedQuad> getQuads(ModelFacing facing, ModelRenderLayer layer) {
        return (layer == ModelRenderLayer.TRANSLUCENT ? translucentQuads : cutoutQuads).get(facing);
    }

    private void putQuads(ModelFacing facing, List<BakedQuad> facingQuads) {
        List<BakedQuad> annotated = subdivideOversizedQuads(annotatePbrMergedQuads(facingQuads));
        List<BakedQuad> cutout = new ArrayList<>();
        List<BakedQuad> translucent = new ArrayList<>();
        for (BakedQuad quad : annotated) {
            (quad.getRenderLayer() == ModelRenderLayer.TRANSLUCENT ? translucent : cutout).add(quad);
        }
        quads.put(facing, Collections.unmodifiableList(annotated));
        cutoutQuads.put(facing, Collections.unmodifiableList(cutout));
        translucentQuads.put(facing, Collections.unmodifiableList(translucent));
    }

    /**
     * Subdivide multi-block rectangular quads (such as 1x3, 2x3, or 3x3 formed controller faces) into
     * 1x1 block-sized tiles with linearly interpolated vertices and UVs. Shaders compute POM depth in
     * per-quad UV space ({@code vTexCoordAM.zw}), so splitting oversized faces keeps tangent-space X/Y
     * aspect ratios 1:1 and matches regular 1x1 block parallax depth from every viewing angle.
     */
    private static List<BakedQuad> subdivideOversizedQuads(List<BakedQuad> quads) {
        List<BakedQuad> out = new ArrayList<>(quads.size());
        for (BakedQuad q : quads) {
            double[][] v = q.getVertices();
            double[][] uv = q.getUv();
            if (v.length != 4 || uv.length != 4) {
                out.add(q);
                continue;
            }
            double len1 = dist3(v[0], v[1]);
            double len2 = dist3(v[0], v[3]);
            if (len1 <= 1.001D && len2 <= 1.001D) {
                out.add(q);
                continue;
            }
            // Verify bilinear rectangle before splitting.
            if (!isBilinearRect(v, uv)) {
                out.add(q);
                continue;
            }
            int steps1 = Math.max(1, (int) Math.ceil(len1 - 1.0E-4D));
            int steps2 = Math.max(1, (int) Math.ceil(len2 - 1.0E-4D));
            for (int i = 0; i < steps1; i++) {
                double s0 = (double) i / steps1;
                double s1 = (double) (i + 1) / steps1;
                for (int j = 0; j < steps2; j++) {
                    double t0 = (double) j / steps2;
                    double t1 = (double) (j + 1) / steps2;
                    double[][] sv = new double[][] { bilerp3(v, s0, t0), bilerp3(v, s1, t0), bilerp3(v, s1, t1),
                        bilerp3(v, s0, t1) };
                    double[][] suv = new double[][] { bilerp2(uv, s0, t0), bilerp2(uv, s1, t0), bilerp2(uv, s1, t1),
                        bilerp2(uv, s0, t1) };
                    out.add(
                        new BakedQuad(
                            q.getTexture(),
                            null,
                            q.getCullDirection(),
                            q.getNormal(),
                            sv,
                            suv,
                            q.isFullBright(),
                            q.isShade(),
                            q.isBoundaryFace(),
                            q.getRenderLayer(),
                            q.getPbrMergedTexture(),
                            q.isPbrSuppressedOverlay()));
                }
            }
        }
        return out;
    }

    private static double dist3(double[] a, double[] b) {
        double dx = b[0] - a[0];
        double dy = b[1] - a[1];
        double dz = b[2] - a[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double quadArea(BakedQuad q) {
        double[][] v = q.getVertices();
        if (v.length < 4) return 0.0D;
        return dist3(v[0], v[1]) * dist3(v[0], v[3]);
    }

    private static boolean isBilinearRect(double[][] v, double[][] uv) {
        for (int k = 0; k < 3; k++) {
            if (Math.abs((v[1][k] + v[3][k] - v[0][k]) - v[2][k]) > 1.0E-4D) return false;
        }
        for (int k = 0; k < 2; k++) {
            if (Math.abs((uv[1][k] + uv[3][k] - uv[0][k]) - uv[2][k]) > 1.0E-4D) return false;
        }
        return true;
    }

    private static double[] bilerp3(double[][] v, double s, double t) {
        return new double[] { v[0][0] + s * (v[1][0] - v[0][0]) + t * (v[3][0] - v[0][0]),
            v[0][1] + s * (v[1][1] - v[0][1]) + t * (v[3][1] - v[0][1]),
            v[0][2] + s * (v[1][2] - v[0][2]) + t * (v[3][2] - v[0][2]) };
    }

    private static double[] bilerp2(double[][] uv, double s, double t) {
        return new double[] { uv[0][0] + s * (uv[1][0] - uv[0][0]) + t * (uv[3][0] - uv[0][0]),
            uv[0][1] + s * (uv[1][1] - uv[0][1]) + t * (uv[3][1] - uv[0][1]) };
    }

    private static List<BakedQuad> annotatePbrMergedQuads(List<BakedQuad> facingQuads) {
        if (facingQuads.size() < 2) return facingQuads;

        List<BakedQuad> overlays = new ArrayList<>();
        List<BakedQuad> bases = new ArrayList<>();
        for (BakedQuad q : facingQuads) {
            if (q.getRenderLayer() != ModelRenderLayer.CUTOUT) continue;
            if (PbrMergedTextures.isOverlayTexture(q.getTexture())) {
                overlays.add(q);
            } else if (!q.isFullBright()) {
                bases.add(q);
            }
        }
        if (overlays.isEmpty() || bases.isEmpty()) return facingQuads;

        Map<String, Set<String>> baseToOverlays = new HashMap<>();
        Map<String, Double> baseArea = new HashMap<>();
        Map<String, List<PbrMergedTextures.UvRotation>> baseRotations = new HashMap<>();
        for (BakedQuad b : bases) {
            if (PbrMergedTextures.isExcludedBase(b.getTexture())) continue;
            double bArea = quadArea(b);
            for (BakedQuad o : overlays) {
                if (b.getNormal() != o.getNormal()) continue;
                if (b.getTexture()
                    .equals(o.getTexture())) continue;
                if (!areCoplanarOverlapping(b, o)) continue;
                // Do not pair tiny 16x16 detail buttons (e.g. controller_north_c) with 128x128 formed light atlases.
                if (o.getTexture()
                    .contains("controller_formed")
                    && !b.getTexture()
                        .contains("controller_formed")) {
                    continue;
                }
                baseToOverlays.computeIfAbsent(b.getTexture(), k -> new HashSet<>())
                    .add(o.getTexture());
                baseArea.merge(b.getTexture(), bArea, Double::sum);
                int relRot = computeRelativeUvRotation(b.getUv(), o.getUv());
                if (relRot != 0) {
                    double[] uBounds = uvMinMax(o.getUv(), 0);
                    double[] vBounds = uvMinMax(o.getUv(), 1);
                    baseRotations.computeIfAbsent(b.getTexture(), k -> new ArrayList<>())
                        .add(
                            new PbrMergedTextures.UvRotation(
                                o.getTexture(),
                                uBounds[0],
                                vBounds[0],
                                uBounds[1],
                                vBounds[1],
                                relRot));
                }
            }
        }
        if (baseToOverlays.isEmpty()) return facingQuads;

        // Sort bases by largest total area descending so primary casing always owns the overlay mapping.
        List<Map.Entry<String, Set<String>>> orderedEntries = new ArrayList<>(baseToOverlays.entrySet());
        orderedEntries.sort(
            (a, b) -> Double.compare(baseArea.getOrDefault(b.getKey(), 0.0D), baseArea.getOrDefault(a.getKey(), 0.0D)));

        Map<String, String> baseMerged = new HashMap<>();
        Map<String, String> overlayMerged = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : orderedEntries) {
            String merged = PbrMergedTextures
                .defineComposite(entry.getKey(), entry.getValue(), baseRotations.get(entry.getKey()));
            if (merged != null) {
                baseMerged.put(entry.getKey(), merged);
                for (String ov : entry.getValue()) {
                    overlayMerged.putIfAbsent(ov, merged);
                }
            }
        }
        if (baseMerged.isEmpty()) return facingQuads;

        List<BakedQuad> result = new ArrayList<>(facingQuads.size());
        for (BakedQuad q : facingQuads) {
            String ovM = overlayMerged.get(q.getTexture());
            if (ovM != null) {
                result.add(q.withPbrMerged(ovM, true));
                continue;
            }
            String baseM = baseMerged.get(q.getTexture());
            if (baseM != null && !q.isFullBright()) {
                result.add(q.withPbrMerged(baseM, false));
                continue;
            }
            result.add(q);
        }
        return result;
    }

    private static boolean areCoplanarOverlapping(BakedQuad a, BakedQuad b) {
        ForgeDirection n = a.getNormal();
        int axis = n.offsetX != 0 ? 0 : (n.offsetY != 0 ? 1 : 2);
        int uAxis = (axis + 1) % 3;
        int vAxis = (axis + 2) % 3;

        double planeA = axisMean(a.getVertices(), axis);
        double planeB = axisMean(b.getVertices(), axis);
        if (Math.abs(planeA - planeB) > 0.05D / 16.0D) return false;

        double[] aU = axisMinMax(a.getVertices(), uAxis);
        double[] bU = axisMinMax(b.getVertices(), uAxis);
        if (Math.min(aU[1], bU[1]) - Math.max(aU[0], bU[0]) <= 0.05D / 16.0D) return false;

        double[] aV = axisMinMax(a.getVertices(), vAxis);
        double[] bV = axisMinMax(b.getVertices(), vAxis);
        return Math.min(aV[1], bV[1]) - Math.max(aV[0], bV[0]) > 0.05D / 16.0D;
    }

    private static double axisMean(double[][] verts, int axis) {
        double sum = 0.0D;
        for (double[] v : verts) sum += v[axis];
        return sum / verts.length;
    }

    private static double[] axisMinMax(double[][] verts, int axis) {
        double lo = Double.POSITIVE_INFINITY;
        double hi = Double.NEGATIVE_INFINITY;
        for (double[] v : verts) {
            if (v[axis] < lo) lo = v[axis];
            if (v[axis] > hi) hi = v[axis];
        }
        return new double[] { lo, hi };
    }

    private static double[] uvMinMax(double[][] uv, int axis) {
        double lo = Double.POSITIVE_INFINITY;
        double hi = Double.NEGATIVE_INFINITY;
        for (double[] p : uv) {
            if (p[axis] < lo) lo = p[axis];
            if (p[axis] > hi) hi = p[axis];
        }
        return new double[] { lo, hi };
    }

    private static int computeRelativeUvRotation(double[][] baseUv, double[][] ovUv) {
        // Compare edge 0->1 UV direction of base vs overlay to detect 90/180/270 deg UV rotations.
        double bu = baseUv[1][0] - baseUv[0][0];
        double bv = baseUv[1][1] - baseUv[0][1];
        double ou = ovUv[1][0] - ovUv[0][0];
        double ov = ovUv[1][1] - ovUv[0][1];
        double bLen = Math.hypot(bu, bv);
        double oLen = Math.hypot(ou, ov);
        if (bLen < 1e-6 || oLen < 1e-6) return 0;
        double dot = (bu * ou + bv * ov) / (bLen * oLen);
        double cross = (bu * ov - bv * ou) / (bLen * oLen);
        if (dot > 0.7) return 0;
        if (dot < -0.7) return 180;
        return cross > 0 ? 90 : 270;
    }

    public int getMaxQuadCount() {
        int max = 0;
        for (List<BakedQuad> facingQuads : this.quads.values()) {
            max = Math.max(max, facingQuads.size());
        }
        return max;
    }

    private static List<BakedQuad> bakeFacing(ModernModel model, ModelFacing facing, double offsetX, double offsetY,
        double offsetZ, boolean modelBoundsAreWorldBoundary, VertexTransform transform) {
        List<BakedQuad> bakedQuads = new ArrayList<>();
        ModelBounds bounds = calculateBounds(model, facing, offsetX, offsetY, offsetZ, transform);
        for (ModelElement element : model.getElements()) {
            for (ModelFace face : element.getFaces()
                .values()) {
                bakedQuads.add(
                    bakeFace(
                        model,
                        element,
                        face,
                        facing,
                        bounds,
                        offsetX,
                        offsetY,
                        offsetZ,
                        modelBoundsAreWorldBoundary,
                        transform));
            }
        }
        return bakedQuads;
    }

    private static List<BakedQuad> bakeRawFacing(ModernModel model, ModelFacing facing, VertexTransform transform) {
        List<BakedQuad> bakedQuads = new ArrayList<>();
        ModelBounds bounds = calculateRawBounds(model, facing, transform);
        for (ModelElement element : model.getElements()) {
            for (ModelFace face : element.getFaces()
                .values()) {
                bakedQuads.add(bakeRawFace(model, element, face, facing, bounds, transform));
            }
        }
        return bakedQuads;
    }

    private static BakedQuad bakeFace(ModernModel model, ModelElement element, ModelFace face, ModelFacing facing,
        ModelBounds bounds, double offsetX, double offsetY, double offsetZ, boolean modelBoundsAreWorldBoundary,
        VertexTransform transform) {
        double[][] vertices = faceVertices(element, face.getSide());
        double[][] rotatedVertices = new double[4][3];
        for (int i = 0; i < vertices.length; i++) {
            rotatedVertices[i] = transform
                .apply(rotateY(offset(vertices[i], offsetX, offsetY, offsetZ), facing), facing);
        }

        String cullFace = face.getCullFace();
        ForgeDirection cullDirection = cullFace != null ? rotateDirection(toDirection(cullFace), facing)
            : ForgeDirection.UNKNOWN;
        ForgeDirection normal = rotateDirection(face.getSide(), facing);
        // Source controller models span several blocks. Their cullface hints cannot be
        // tested against the controller's immediate neighbors, nor can inserted cells.
        if (!modelBoundsAreWorldBoundary || !isOwnerBoundaryFace(rotatedVertices, normal, cullDirection)) {
            cullDirection = ForgeDirection.UNKNOWN;
        }
        return new BakedQuad(
            resolveTexture(model, face.getTexture()),
            cullFace,
            cullDirection,
            normal,
            rotatedVertices,
            rotateUv(uvVertices(face, face.getSide()), face.getRotation()),
            face.isFullBright(),
            element.isShade(),
            modelBoundsAreWorldBoundary && isBoundaryFace(rotatedVertices, normal, bounds),
            face.getRenderLayer(element.getRenderLayer()));
    }

    private static BakedQuad bakeRawFace(ModernModel model, ModelElement element, ModelFace face, ModelFacing facing,
        ModelBounds bounds, VertexTransform transform) {
        double[][] vertices = faceVertices(element, face.getSide());
        double[][] transformedVertices = new double[4][3];
        for (int i = 0; i < vertices.length; i++) {
            transformedVertices[i] = transform.apply(vertices[i], facing);
        }

        ForgeDirection normal = transformedNormal(transformedVertices, rotateDirection(face.getSide(), facing));
        return new BakedQuad(
            resolveTexture(model, face.getTexture()),
            face.getCullFace(),
            ForgeDirection.UNKNOWN,
            normal,
            transformedVertices,
            rotateUv(uvVertices(face, face.getSide()), face.getRotation()),
            face.isFullBright(),
            element.isShade(),
            isBoundaryFace(transformedVertices, normal, bounds),
            face.getRenderLayer(element.getRenderLayer()));
    }

    private static boolean isBoundaryFace(double[][] vertices, ForgeDirection normal, ModelBounds bounds) {
        switch (normal) {
            case DOWN:
                return isPlaneAt(vertices, 1, bounds.minY);
            case UP:
                return isPlaneAt(vertices, 1, bounds.maxY);
            case NORTH:
                return isPlaneAt(vertices, 2, bounds.minZ);
            case SOUTH:
                return isPlaneAt(vertices, 2, bounds.maxZ);
            case WEST:
                return isPlaneAt(vertices, 0, bounds.minX);
            case EAST:
                return isPlaneAt(vertices, 0, bounds.maxX);
            default:
                return true;
        }
    }

    private static boolean isOwnerBoundaryFace(double[][] vertices, ForgeDirection normal,
        ForgeDirection cullDirection) {
        if (normal != cullDirection || cullDirection == ForgeDirection.UNKNOWN) return false;
        int axis = normal.offsetX != 0 ? 0 : normal.offsetY != 0 ? 1 : 2;
        double boundary = normal.offsetX + normal.offsetY + normal.offsetZ > 0 ? 1.0D : 0.0D;
        if (!isPlaneAt(vertices, axis, boundary)) return false;
        for (double[] vertex : vertices) {
            for (int coordinate = 0; coordinate < 3; coordinate++) {
                if (vertex[coordinate] < -BOUNDARY_EPSILON || vertex[coordinate] > 1.0D + BOUNDARY_EPSILON)
                    return false;
            }
        }
        return true;
    }

    private static ForgeDirection transformedNormal(double[][] vertices, ForgeDirection fallback) {
        double ax = vertices[1][0] - vertices[0][0];
        double ay = vertices[1][1] - vertices[0][1];
        double az = vertices[1][2] - vertices[0][2];
        double bx = vertices[2][0] - vertices[0][0];
        double by = vertices[2][1] - vertices[0][1];
        double bz = vertices[2][2] - vertices[0][2];
        double nx = ay * bz - az * by;
        double ny = az * bx - ax * bz;
        double nz = ax * by - ay * bx;
        double magnitude = Math.max(Math.abs(nx), Math.max(Math.abs(ny), Math.abs(nz)));
        if (magnitude < 1.0E-12D) return fallback;
        if (Math.abs(nx) == magnitude) return nx > 0 ? ForgeDirection.EAST : ForgeDirection.WEST;
        if (Math.abs(ny) == magnitude) return ny > 0 ? ForgeDirection.UP : ForgeDirection.DOWN;
        return nz > 0 ? ForgeDirection.SOUTH : ForgeDirection.NORTH;
    }

    private static boolean isPlaneAt(double[][] vertices, int axis, double boundary) {
        for (double[] vertex : vertices) {
            if (Math.abs(vertex[axis] - boundary) > BOUNDARY_EPSILON) {
                return false;
            }
        }
        return true;
    }

    private static ModelBounds calculateBounds(ModernModel model, ModelFacing facing, double offsetX, double offsetY,
        double offsetZ, VertexTransform transform) {
        ModelBounds bounds = new ModelBounds();
        for (ModelElement element : model.getElements()) {
            double x1 = element.getFrom()[0] / 16.0D;
            double y1 = element.getFrom()[1] / 16.0D;
            double z1 = element.getFrom()[2] / 16.0D;
            double x2 = element.getTo()[0] / 16.0D;
            double y2 = element.getTo()[1] / 16.0D;
            double z2 = element.getTo()[2] / 16.0D;
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x1, y1, z1 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x1, y1, z2 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x2, y1, z1 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x2, y1, z2 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x1, y2, z1 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x1, y2, z2 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x2, y2, z1 }, offsetX, offsetY, offsetZ), facing), facing));
            bounds.accept(
                transform
                    .apply(rotateY(offset(new double[] { x2, y2, z2 }, offsetX, offsetY, offsetZ), facing), facing));
        }
        return bounds;
    }

    private static ModelBounds calculateRawBounds(ModernModel model, ModelFacing facing, VertexTransform transform) {
        ModelBounds bounds = new ModelBounds();
        for (ModelElement element : model.getElements()) {
            double x1 = element.getFrom()[0] / 16.0D;
            double y1 = element.getFrom()[1] / 16.0D;
            double z1 = element.getFrom()[2] / 16.0D;
            double x2 = element.getTo()[0] / 16.0D;
            double y2 = element.getTo()[1] / 16.0D;
            double z2 = element.getTo()[2] / 16.0D;
            bounds.accept(transform.apply(new double[] { x1, y1, z1 }, facing));
            bounds.accept(transform.apply(new double[] { x1, y1, z2 }, facing));
            bounds.accept(transform.apply(new double[] { x2, y1, z1 }, facing));
            bounds.accept(transform.apply(new double[] { x2, y1, z2 }, facing));
            bounds.accept(transform.apply(new double[] { x1, y2, z1 }, facing));
            bounds.accept(transform.apply(new double[] { x1, y2, z2 }, facing));
            bounds.accept(transform.apply(new double[] { x2, y2, z1 }, facing));
            bounds.accept(transform.apply(new double[] { x2, y2, z2 }, facing));
        }
        return bounds;
    }

    private static class ModelBounds {

        private double minX = Double.POSITIVE_INFINITY;
        private double minY = Double.POSITIVE_INFINITY;
        private double minZ = Double.POSITIVE_INFINITY;
        private double maxX = Double.NEGATIVE_INFINITY;
        private double maxY = Double.NEGATIVE_INFINITY;
        private double maxZ = Double.NEGATIVE_INFINITY;

        private void accept(double[] vertex) {
            this.minX = Math.min(this.minX, vertex[0]);
            this.minY = Math.min(this.minY, vertex[1]);
            this.minZ = Math.min(this.minZ, vertex[2]);
            this.maxX = Math.max(this.maxX, vertex[0]);
            this.maxY = Math.max(this.maxY, vertex[1]);
            this.maxZ = Math.max(this.maxZ, vertex[2]);
        }
    }

    private static String resolveTexture(ModernModel model, String texture) {
        String key = texture;
        int safety = 0;
        while (key.startsWith("#") && safety++ < 8) {
            String resolved = model.getTextures()
                .get(key.substring(1));
            if (resolved == null) {
                return key;
            }
            key = resolved;
        }
        return key;
    }

    private static double[][] faceVertices(ModelElement element, ForgeDirection side) {
        double x1 = element.getFrom()[0] / 16.0D;
        double y1 = element.getFrom()[1] / 16.0D;
        double z1 = element.getFrom()[2] / 16.0D;
        double x2 = element.getTo()[0] / 16.0D;
        double y2 = element.getTo()[1] / 16.0D;
        double z2 = element.getTo()[2] / 16.0D;

        switch (side) {
            case DOWN:
                return new double[][] { { x1, y1, z2 }, { x1, y1, z1 }, { x2, y1, z1 }, { x2, y1, z2 } };
            case UP:
                return new double[][] { { x2, y2, z2 }, { x2, y2, z1 }, { x1, y2, z1 }, { x1, y2, z2 } };
            case NORTH:
                return new double[][] { { x1, y2, z1 }, { x2, y2, z1 }, { x2, y1, z1 }, { x1, y1, z1 } };
            case SOUTH:
                return new double[][] { { x1, y2, z2 }, { x1, y1, z2 }, { x2, y1, z2 }, { x2, y2, z2 } };
            case WEST:
                return new double[][] { { x1, y2, z2 }, { x1, y2, z1 }, { x1, y1, z1 }, { x1, y1, z2 } };
            case EAST:
                return new double[][] { { x2, y1, z2 }, { x2, y1, z1 }, { x2, y2, z1 }, { x2, y2, z2 } };
            default:
                return new double[0][0];
        }
    }

    private static double[][] uvVertices(ModelFace face, ForgeDirection side) {
        double u1 = face.getMinU();
        double v1 = face.getMinV();
        double u2 = face.getMaxU();
        double v2 = face.getMaxV();

        switch (side) {
            case DOWN:
                return new double[][] { { u1, v2 }, { u1, v1 }, { u2, v1 }, { u2, v2 } };
            case UP:
                return new double[][] { { u2, v2 }, { u2, v1 }, { u1, v1 }, { u1, v2 } };
            case NORTH:
                return new double[][] { { u2, v1 }, { u1, v1 }, { u1, v2 }, { u2, v2 } };
            case SOUTH:
                return new double[][] { { u1, v1 }, { u1, v2 }, { u2, v2 }, { u2, v1 } };
            case WEST:
                return new double[][] { { u2, v1 }, { u1, v1 }, { u1, v2 }, { u2, v2 } };
            case EAST:
                return new double[][] { { u1, v2 }, { u2, v2 }, { u2, v1 }, { u1, v1 } };
            default:
                return new double[][] { { u1, v2 }, { u1, v1 }, { u2, v1 }, { u2, v2 } };
        }
    }

    private static double[][] rotateUv(double[][] uv, int rotation) {
        int steps = ((rotation % 360) + 360) % 360 / 90;
        if (steps == 0) {
            return uv;
        }

        double[][] rotated = new double[uv.length][2];
        for (int i = 0; i < uv.length; i++) {
            rotated[i] = uv[(i + steps) % uv.length];
        }
        return rotated;
    }

    private static double[] rotateY(double[] vertex, ModelFacing facing) {
        double x = vertex[0] - 0.5D;
        double z = vertex[2] - 0.5D;
        double rotatedX = x;
        double rotatedZ = z;

        switch (facing) {
            case EAST:
                rotatedX = -z;
                rotatedZ = x;
                break;
            case SOUTH:
                rotatedX = -x;
                rotatedZ = -z;
                break;
            case WEST:
                rotatedX = z;
                rotatedZ = -x;
                break;
            case NORTH:
            default:
                break;
        }

        return new double[] { rotatedX + 0.5D, vertex[1], rotatedZ + 0.5D };
    }

    private static double[] offset(double[] vertex, double offsetX, double offsetY, double offsetZ) {
        return new double[] { vertex[0] + offsetX, vertex[1] + offsetY, vertex[2] + offsetZ };
    }

    private static ForgeDirection rotateDirection(ForgeDirection direction, ModelFacing facing) {
        if (direction == ForgeDirection.UP || direction == ForgeDirection.DOWN || direction == ForgeDirection.UNKNOWN) {
            return direction;
        }

        ForgeDirection current = direction;
        int rotations = facing.getMeta();
        for (int i = 0; i < rotations; i++) {
            current = rotateDirectionClockwise(current);
        }
        return current;
    }

    private static ForgeDirection rotateDirectionClockwise(ForgeDirection direction) {
        switch (direction) {
            case NORTH:
                return ForgeDirection.EAST;
            case EAST:
                return ForgeDirection.SOUTH;
            case SOUTH:
                return ForgeDirection.WEST;
            case WEST:
                return ForgeDirection.NORTH;
            default:
                return direction;
        }
    }

    private static ForgeDirection toDirection(String side) {
        if ("down".equals(side)) {
            return ForgeDirection.DOWN;
        }
        if ("up".equals(side)) {
            return ForgeDirection.UP;
        }
        if ("north".equals(side)) {
            return ForgeDirection.NORTH;
        }
        if ("south".equals(side)) {
            return ForgeDirection.SOUTH;
        }
        if ("west".equals(side)) {
            return ForgeDirection.WEST;
        }
        if ("east".equals(side)) {
            return ForgeDirection.EAST;
        }
        return ForgeDirection.UNKNOWN;
    }

    public interface VertexTransform {

        double[] apply(double[] vertex, ModelFacing facing);
    }

    private enum IdentityTransform implements VertexTransform {

        INSTANCE;

        @Override
        public double[] apply(double[] vertex, ModelFacing facing) {
            return vertex;
        }
    }
}
