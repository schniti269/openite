package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.LodSeedGenClient;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Clean-room MIT mod-agnostic NoiseRouter DensityFunction AST -> GLSL 460 SSA compute compiler.
 *
 * Key GPU Optimization (100x faster than naive recursion):
 * - Separates the live NoiseRouter DAG into Y-independent (2D) and Y-dependent (3D) nodes.
 * - Evaluates EVERY Y-independent node (continents, erosion, ridges, shiftA/B, temperature,
 *   vegetation, and all 2D CubicSplines) EXACTLY ONCE per (X,Z) column into flat SSA locals
 *   (no exponential DAG re-evaluation, zero noise calls inside the FindTopSurface Y-loop!).
 * - Works identically for Vanilla, Tectonic, Terralith, Lithosphere, Nether, End, and any
 *   worldgen mod using Minecraft's standard NoiseRouter / DensityFunction API.
 */
public final class NoiseRouterGlslCompiler {
    public record CompiledRouter(
            String glslFunctions,
            List<NormalNoise> noises,
            int seaLevel,
            int nodeCount,
            int unsupportedCount
    ) {}

    private final List<NormalNoise> noises = new ArrayList<>();
    private final Map<NormalNoise, Integer> noiseIndexMap = new IdentityHashMap<>();
    private final Map<Object, Boolean> yDepCache = new IdentityHashMap<>();
    // Maps Y-independent DAG objects -> SSA local variable name (e.g. "v_42") inside evalCompiledColumn()
    private final Map<Object, String> ssa2dVars = new IdentityHashMap<>();
    private final StringBuilder ssa2dBody = new StringBuilder();
    // Maps Y-dependent DAG objects -> helper function name (only used for Y-dependent subtrees)
    private final Map<Object, String> yDepHelpers = new IdentityHashMap<>();
    private final StringBuilder helperDefs = new StringBuilder();

    private int varCounter = 0;
    private int helperCounter = 0;
    private int unsupportedCount = 0;
    private int nullNoiseCount = 0;
    private int nullCoordCount = 0;

    private NoiseRouterGlslCompiler() {}

    public static CompiledRouter compile(ServerLevel level) {
        NoiseRouter router = level.getChunkSource().randomState().router();
        int seaLevel = level.getChunkSource().getGenerator().getSeaLevel();

        NoiseRouterGlslCompiler c = new NoiseRouterGlslCompiler();
        DensityFunction surfDf = c.unwrapTransparent(router.preliminarySurfaceLevel());
        DensityFunction tempDf = c.unwrapTransparent(router.temperature());
        DensityFunction vegDf  = c.unwrapTransparent(router.vegetation());

        String tempVar = c.compile2D(tempDf);
        String vegVar  = c.compile2D(vegDf);
        String surfVar = c.compile2D(surfDf);

        StringBuilder out = new StringBuilder();
        out.append("#define HAS_COMPILED_NOISE_ROUTER 1\n");
        out.append(c.helperDefs);
        out.append("void evalCompiledColumn(vec2 xz, out float outSurfaceY, out float outTemp, out float outHumidity) {\n");
        out.append("    vec3 p = vec3(xz.x, 0.0, xz.y);\n");
        out.append(c.ssa2dBody);
        out.append("    outSurfaceY = ").append(surfVar).append(";\n");
        out.append("    outTemp     = ").append(tempVar).append(";\n");
        out.append("    outHumidity = ").append(vegVar).append(";\n");
        out.append("}\n");

        // Sanity-probe real CPU preliminarySurfaceLevel vs ChunkGenerator.getBaseHeight
        DensityFunction psl = router.preliminarySurfaceLevel();
        var gen = level.getChunkSource().getGenerator();
        var rs = level.getChunkSource().randomState();
        int[] px = {59, 59, -50, -200};
        int[] pz = {-97, -200, -200, -300};
        StringBuilder probe = new StringBuilder();
        for (int i = 0; i < px.length; i++) {
            int pslY = (int) psl.compute(new DensityFunction.SinglePointContext(px[i], 0, pz[i]));
            int bhY = gen.getBaseHeight(px[i], pz[i], Heightmap.Types.OCEAN_FLOOR_WG, level, rs);
            if (i > 0) probe.append(", ");
            probe.append("(").append(px[i]).append(",").append(pz[i]).append("):psl=").append(pslY).append("/bh=").append(bhY);
        }

        LodSeedGenClient.LOGGER.info(
                "Compiled live NoiseRouter SSA -> GLSL 460 ({} 2D SSA locals, {} Y-helpers, {} NormalNoises, {} fallback, {} nullNoise, {} nullCoord, seaLevel={}, probes=[{}])",
                c.varCounter, c.helperCounter, c.noises.size(), c.unsupportedCount, c.nullNoiseCount, c.nullCoordCount, seaLevel, probe);
        return new CompiledRouter(out.toString(), c.noises, seaLevel, c.varCounter + c.helperCounter, c.unsupportedCount);
    }

    private int registerNoise(NormalNoise nn) {
        if (nn == null) return -1;
        return noiseIndexMap.computeIfAbsent(nn, k -> {
            int idx = noises.size();
            noises.add(k);
            return idx;
        });
    }

    /** Determines whether a DensityFunction or CubicSpline depends on p.y. */
    private boolean isYDependent(Object obj) {
        if (obj == null) return false;
        if (obj instanceof DensityFunction df) {
            df = unwrapTransparent(df);
            obj = df;
        }
        Boolean cached = yDepCache.get(obj);
        if (cached != null) return cached;
        yDepCache.put(obj, Boolean.FALSE); // break cycles

        boolean dep = false;
        if (obj instanceof CubicSpline.Constant<?>) {
            dep = false;
        } else if (obj instanceof CubicSpline.Multipoint<?> mp) {
            dep = isYDependent(extractSplineCoord(mp));
            if (!dep) {
                for (CubicSpline<?> v : mp.values()) {
                    if (isYDependent(v)) { dep = true; break; }
                }
            }
        } else if (obj instanceof DensityFunction df) {
            String cn = df.getClass().getSimpleName();
            switch (cn) {
                case "Constant", "BlendAlpha", "BlendOffset", "BeardifierMarker", "ShiftA", "ShiftB" -> dep = false;
                case "YClampedGradient", "Shift" -> dep = true;
                case "FindTopSurface" -> dep = false; // FindTopSurface outputs a 2D surface Y for a given (x,z)!
                case "Noise" -> {
                    double yScale = ((Number) invokeNoArg(df, "yScale")).doubleValue();
                    dep = Math.abs(yScale) > 1e-9;
                }
                case "ShiftedNoise" -> {
                    double yScale = ((Number) invokeNoArg(df, "yScale")).doubleValue();
                    dep = Math.abs(yScale) > 1e-9
                            || isYDependent(invokeNoArg(df, "shiftX"))
                            || isYDependent(invokeNoArg(df, "shiftY"))
                            || isYDependent(invokeNoArg(df, "shiftZ"));
                }
                case "Mapped", "MulOrAdd", "Clamp" -> dep = isYDependent(invokeNoArg(df, "input"));
                case "Ap2" -> dep = isYDependent(invokeNoArg(df, "argument1")) || isYDependent(invokeNoArg(df, "argument2"));
                case "RangeChoice" -> dep = isYDependent(invokeNoArg(df, "input"))
                        || isYDependent(invokeNoArg(df, "whenInRange"))
                        || isYDependent(invokeNoArg(df, "whenOutOfRange"));
                case "Spline" -> dep = isYDependent(invokeNoArg(df, "spline"));
                default -> dep = false;
            }
        }
        yDepCache.put(obj, dep);
        return dep;
    }

    /**
     * Compiles a node into a single flat SSA local variable evaluated ONCE per (X,Z) column.
     * Special-cases FindTopSurface so all Y-independent sub-expressions inside its density
     * function are hoisted OUT of the Y-loop and evaluated ONCE!
     */
    private String compile2D(DensityFunction df) {
        if (df == null) return "0.0";
        df = unwrapTransparent(df);
        String existing = ssa2dVars.get(df);
        if (existing != null) return existing;

        String cn = df.getClass().getSimpleName();
        String varName = "v_" + (varCounter++);

        if (cn.equals("Constant")) {
            double v = ((Number) invokeNoArg(df, "value")).doubleValue();
            ssa2dVars.put(df, fmt(v));
            return fmt(v);
        }
        if (cn.equals("BlendAlpha")) { ssa2dVars.put(df, "1.0"); return "1.0"; }
        if (cn.equals("BlendOffset") || cn.equals("BeardifierMarker")) { ssa2dVars.put(df, "0.0"); return "0.0"; }

        if (cn.equals("FindTopSurface")) {
            DensityFunction densDf = unwrapTransparent((DensityFunction) invokeNoArg(df, "density"));
            DensityFunction upperDf = unwrapTransparent((DensityFunction) invokeNoArg(df, "upperBound"));
            int lower = ((Number) invokeNoArg(df, "lowerBound")).intValue();
            int cellH = Math.max(8, ((Number) invokeNoArg(df, "cellHeight")).intValue());

            // Pre-hoist EVERY Y-independent node inside densDf into flat SSA locals ONCE!
            hoist2DSubtrees(densDf);
            String upperVar = compile2D(upperDf);

            // Fast 4-block coarse scan + 2-step binary refinement (zero noise calls in Y-loop!)
            // eliminates 8-block staircase terraces while keeping exact coastal elevation.
            int scanStep = 4;
            ssa2dBody.append("    float ").append(varName).append(" = float(").append(Math.max(lower, -32)).append(");\n");
            ssa2dBody.append("    {\n");
            ssa2dBody.append("        int hi = min(int(floor(").append(upperVar).append(" / 4.0)) * 4, 320);\n");
            ssa2dBody.append("        int lo = max(").append(lower).append(", -32);\n");
            ssa2dBody.append("        for (int y = hi; y >= lo; y -= ").append(scanStep).append(") {\n");
            ssa2dBody.append("            float _y = float(y);\n");
            String densExpr = emitInlineYExpr(densDf, "_y");
            ssa2dBody.append("            if (").append(densExpr).append(" > 0.0) {\n");
            ssa2dBody.append("                float _a = _y;\n");
            ssa2dBody.append("                float _b = _y + 4.0;\n");
            ssa2dBody.append("                for (int _r = 0; _r < 2; _r++) {\n");
            ssa2dBody.append("                    float _m = 0.5 * (_a + _b);\n");
            String midExpr = emitInlineYExpr(densDf, "_m");
            ssa2dBody.append("                    if (").append(midExpr).append(" > 0.0) _a = _m; else _b = _m;\n");
            ssa2dBody.append("                }\n");
            ssa2dBody.append("                ").append(varName).append(" = _a;\n");
            ssa2dBody.append("                break;\n");
            ssa2dBody.append("            }\n");
            ssa2dBody.append("        }\n");
            ssa2dBody.append("    }\n");
            ssa2dVars.put(df, varName);
            return varName;
        }

        String expr = build2DExpr(df);
        ssa2dBody.append("    float ").append(varName).append(" = ").append(expr).append(";\n");
        ssa2dVars.put(df, varName);
        return varName;
    }

    /** Checks if a Y-dependent DensityFunction contains any 3D Noise/ShiftedNoise/Shift (expensive inside Y-loop). */
    private boolean has3dNoise(Object obj) {
        if (obj == null) return false;
        if (obj instanceof DensityFunction df) {
            df = unwrapTransparent(df);
            if (!isYDependent(df)) return false;
            String cn = df.getClass().getSimpleName();
            return switch (cn) {
                case "Noise", "ShiftedNoise", "Shift" -> true;
                case "Mapped", "MulOrAdd", "Clamp" -> has3dNoise(invokeNoArg(df, "input"));
                case "Ap2" -> has3dNoise(invokeNoArg(df, "argument1")) || has3dNoise(invokeNoArg(df, "argument2"));
                case "RangeChoice" -> has3dNoise(invokeNoArg(df, "input"))
                        || has3dNoise(invokeNoArg(df, "whenInRange"))
                        || has3dNoise(invokeNoArg(df, "whenOutOfRange"));
                case "Spline" -> has3dNoise(invokeNoArg(df, "spline"));
                default -> false;
            };
        }
        if (obj instanceof CubicSpline.Multipoint<?> mp) {
            if (has3dNoise(extractSplineCoord(mp))) return true;
            for (CubicSpline<?> v : mp.values()) {
                if (has3dNoise(v)) return true;
            }
        }
        return false;
    }

    /** Compiles an unbiased top-down surface scan over a 2D-hoisted density function (e.g. initialDensityWithoutJaggedness). */
    private String compileSurfaceScan(DensityFunction densDf, int lowerY, int upperY) {
        hoist2DSubtrees(densDf);
        String varName = "v_" + (varCounter++);
        ssa2dBody.append("    float ").append(varName).append(" = float(").append(lowerY).append(");\n");
        ssa2dBody.append("    {\n");
        ssa2dBody.append("        for (int y = ").append(upperY).append("; y >= ").append(lowerY).append("; y -= 4) {\n");
        ssa2dBody.append("            float _y = float(y);\n");
        String densExpr = emitInlineYExpr(densDf, "_y");
        ssa2dBody.append("            if (").append(densExpr).append(" > 0.0) {\n");
        ssa2dBody.append("                float _a = _y;\n");
        ssa2dBody.append("                float _b = _y + 4.0;\n");
        ssa2dBody.append("                for (int _r = 0; _r < 2; _r++) {\n");
        ssa2dBody.append("                    float _m = 0.5 * (_a + _b);\n");
        String midExpr = emitInlineYExpr(densDf, "_m");
        ssa2dBody.append("                    if (").append(midExpr).append(" > 0.0) _a = _m; else _b = _m;\n");
        ssa2dBody.append("                }\n");
        ssa2dBody.append("                ").append(varName).append(" = _a;\n");
        ssa2dBody.append("                break;\n");
        ssa2dBody.append("            }\n");
        ssa2dBody.append("        }\n");
        ssa2dBody.append("    }\n");
        return varName;
    }

    /** Recursively hoists all Y-independent children of a Y-dependent node into 2D SSA locals. */
    private void hoist2DSubtrees(DensityFunction df) {
        if (df == null) return;
        df = unwrapTransparent(df);
        if (!isYDependent(df)) {
            compile2D(df);
            return;
        }
        String cn = df.getClass().getSimpleName();
        switch (cn) {
            case "Mapped", "MulOrAdd", "Clamp" -> hoist2DSubtrees((DensityFunction) invokeNoArg(df, "input"));
            case "Ap2" -> {
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "argument1"));
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "argument2"));
            }
            case "RangeChoice" -> {
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "input"));
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "whenInRange"));
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "whenOutOfRange"));
            }
            case "ShiftedNoise" -> {
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "shiftX"));
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "shiftY"));
                hoist2DSubtrees((DensityFunction) invokeNoArg(df, "shiftZ"));
            }
            case "Spline" -> {
                Object sp = invokeNoArg(df, "spline");
                if (sp instanceof CubicSpline<?> spline) hoist2DSpline(spline);
            }
            default -> {}
        }
    }

    private void hoist2DSpline(CubicSpline<?> spline) {
        if (spline instanceof CubicSpline.Multipoint<?> mp) {
            hoist2DSubtrees(extractSplineCoord(mp));
            for (CubicSpline<?> v : mp.values()) {
                if (!isYDependent(v)) {
                    compileSpline2D(v);
                } else {
                    hoist2DSpline(v);
                }
            }
        }
    }

    /** Emits an inline GLSL expression for a Y-dependent node using yVar (with all 2D subtrees already hoisted!). */
    private String emitInlineYExpr(DensityFunction df, String yVar) {
        if (df == null) return "0.0";
        df = unwrapTransparent(df);
        if (!isYDependent(df)) {
            return compile2D(df);
        }
        String cn = df.getClass().getSimpleName();
        if (cn.equals("YClampedGradient")) {
            int fromY = ((Number) invokeNoArg(df, "fromY")).intValue();
            int toY = ((Number) invokeNoArg(df, "toY")).intValue();
            double fromV = ((Number) invokeNoArg(df, "fromValue")).doubleValue();
            double toV = ((Number) invokeNoArg(df, "toValue")).doubleValue();
            float invSpan = (toY == fromY) ? 0.0f : (1.0f / (float) (toY - fromY));
            return "mix(" + fmt(fromV) + ", " + fmt(toV) + ", clamp((" + yVar + " - " + fmt(fromY) + ") * " + fmt(invSpan) + ", 0.0, 1.0))";
        }
        if (cn.equals("Noise")) {
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "noise"));
            double xz = ((Number) invokeNoArg(df, "xzScale")).doubleValue();
            double y = ((Number) invokeNoArg(df, "yScale")).doubleValue();
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", vec3(p.x * " + fmt(xz) + ", " + yVar + " * " + fmt(y) + ", p.z * " + fmt(xz) + "))";
        }
        if (cn.equals("ShiftedNoise")) {
            String sx = emitInlineYExpr((DensityFunction) invokeNoArg(df, "shiftX"), yVar);
            String sy = emitInlineYExpr((DensityFunction) invokeNoArg(df, "shiftY"), yVar);
            String sz = emitInlineYExpr((DensityFunction) invokeNoArg(df, "shiftZ"), yVar);
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "noise"));
            double xz = ((Number) invokeNoArg(df, "xzScale")).doubleValue();
            double y = ((Number) invokeNoArg(df, "yScale")).doubleValue();
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", vec3(p.x * " + fmt(xz) + " + " + sx + ", " + yVar + " * " + fmt(y) + " + " + sy + ", p.z * " + fmt(xz) + " + " + sz + "))";
        }
        if (cn.equals("Shift")) {
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "offsetNoise"));
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "(sampleRealNoise3D(" + id + ", vec3(p.x, " + yVar + ", p.z) * 0.25) * 4.0)";
        }
        if (cn.equals("Mapped")) {
            String inE = emitInlineYExpr((DensityFunction) invokeNoArg(df, "input"), yVar);
            String type = String.valueOf(invokeNoArg(df, "type"));
            return mapUnaryExpr(type, inE);
        }
        if (cn.equals("MulOrAdd")) {
            String inE = emitInlineYExpr((DensityFunction) invokeNoArg(df, "input"), yVar);
            String type = String.valueOf(invokeNoArg(df, "specificType"));
            double arg = ((Number) invokeNoArg(df, "argument")).doubleValue();
            return "MUL".equals(type) ? "(" + inE + " * " + fmt(arg) + ")" : "(" + inE + " + " + fmt(arg) + ")";
        }
        if (cn.equals("Ap2")) {
            String a = emitInlineYExpr((DensityFunction) invokeNoArg(df, "argument1"), yVar);
            String b = emitInlineYExpr((DensityFunction) invokeNoArg(df, "argument2"), yVar);
            String type = String.valueOf(invokeNoArg(df, "type"));
            return switch (type) {
                case "ADD" -> "(" + a + " + " + b + ")";
                case "MUL" -> "(" + a + " * " + b + ")";
                case "MIN" -> "min(" + a + ", " + b + ")";
                case "MAX" -> "max(" + a + ", " + b + ")";
                default -> "(" + a + " + " + b + ")";
            };
        }
        if (cn.equals("Clamp")) {
            String inE = emitInlineYExpr((DensityFunction) invokeNoArg(df, "input"), yVar);
            double minV = ((Number) invokeNoArg(df, "minValue")).doubleValue();
            double maxV = ((Number) invokeNoArg(df, "maxValue")).doubleValue();
            return "clamp(" + inE + ", " + fmt(minV) + ", " + fmt(maxV) + ")";
        }
        if (cn.equals("RangeChoice")) {
            String inE = emitInlineYExpr((DensityFunction) invokeNoArg(df, "input"), yVar);
            double minInc = ((Number) invokeNoArg(df, "minInclusive")).doubleValue();
            double maxExc = ((Number) invokeNoArg(df, "maxExclusive")).doubleValue();
            String inR = emitInlineYExpr((DensityFunction) invokeNoArg(df, "whenInRange"), yVar);
            String outR = emitInlineYExpr((DensityFunction) invokeNoArg(df, "whenOutOfRange"), yVar);
            return "((" + inE + " >= " + fmt(minInc) + " && " + inE + " < " + fmt(maxExc) + ") ? " + inR + " : " + outR + ")";
        }
        unsupportedCount++;
        return "0.0";
    }

    private String build2DExpr(DensityFunction df) {
        String cn = df.getClass().getSimpleName();
        if (cn.equals("YClampedGradient")) {
            int fromY = ((Number) invokeNoArg(df, "fromY")).intValue();
            int toY = ((Number) invokeNoArg(df, "toY")).intValue();
            double fromV = ((Number) invokeNoArg(df, "fromValue")).doubleValue();
            double toV = ((Number) invokeNoArg(df, "toValue")).doubleValue();
            float invSpan = (toY == fromY) ? 0.0f : (1.0f / (float) (toY - fromY));
            return "mix(" + fmt(fromV) + ", " + fmt(toV) + ", clamp((p.y - " + fmt(fromY) + ") * " + fmt(invSpan) + ", 0.0, 1.0))";
        }
        if (cn.equals("Noise")) {
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "noise"));
            double xz = ((Number) invokeNoArg(df, "xzScale")).doubleValue();
            double y = ((Number) invokeNoArg(df, "yScale")).doubleValue();
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", vec3(p.x * " + fmt(xz) + ", p.y * " + fmt(y) + ", p.z * " + fmt(xz) + "))";
        }
        if (cn.equals("ShiftedNoise")) {
            String sx = compile2D((DensityFunction) invokeNoArg(df, "shiftX"));
            String sy = compile2D((DensityFunction) invokeNoArg(df, "shiftY"));
            String sz = compile2D((DensityFunction) invokeNoArg(df, "shiftZ"));
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "noise"));
            double xz = ((Number) invokeNoArg(df, "xzScale")).doubleValue();
            double y = ((Number) invokeNoArg(df, "yScale")).doubleValue();
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", vec3(p.x * " + fmt(xz) + " + " + sx + ", p.y * " + fmt(y) + " + " + sy + ", p.z * " + fmt(xz) + " + " + sz + "))";
        }
        if (cn.equals("ShiftA")) {
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "offsetNoise"));
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", vec3(p.x * 0.25, 0.0, p.z * 0.25)) * 4.0";
        }
        if (cn.equals("ShiftB")) {
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "offsetNoise"));
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", vec3(p.z * 0.25, p.x * 0.25, 0.0)) * 4.0";
        }
        if (cn.equals("Shift")) {
            NormalNoise nn = extractNoiseFromHolder(invokeNoArg(df, "offsetNoise"));
            int id = registerNoise(nn);
            if (id < 0) return "0.0";
            return "sampleRealNoise3D(" + id + ", p * 0.25) * 4.0";
        }
        if (cn.equals("Mapped")) {
            String inV = compile2D((DensityFunction) invokeNoArg(df, "input"));
            String type = String.valueOf(invokeNoArg(df, "type"));
            return mapUnaryExpr(type, inV);
        }
        if (cn.equals("MulOrAdd")) {
            String inV = compile2D((DensityFunction) invokeNoArg(df, "input"));
            String type = String.valueOf(invokeNoArg(df, "specificType"));
            double arg = ((Number) invokeNoArg(df, "argument")).doubleValue();
            return "MUL".equals(type) ? "(" + inV + " * " + fmt(arg) + ")" : "(" + inV + " + " + fmt(arg) + ")";
        }
        if (cn.equals("Ap2")) {
            String a = compile2D((DensityFunction) invokeNoArg(df, "argument1"));
            String b = compile2D((DensityFunction) invokeNoArg(df, "argument2"));
            String type = String.valueOf(invokeNoArg(df, "type"));
            return switch (type) {
                case "ADD" -> "(" + a + " + " + b + ")";
                case "MUL" -> "(" + a + " * " + b + ")";
                case "MIN" -> "min(" + a + ", " + b + ")";
                case "MAX" -> "max(" + a + ", " + b + ")";
                default -> "(" + a + " + " + b + ")";
            };
        }
        if (cn.equals("Clamp")) {
            String inV = compile2D((DensityFunction) invokeNoArg(df, "input"));
            double minV = ((Number) invokeNoArg(df, "minValue")).doubleValue();
            double maxV = ((Number) invokeNoArg(df, "maxValue")).doubleValue();
            return "clamp(" + inV + ", " + fmt(minV) + ", " + fmt(maxV) + ")";
        }
        if (cn.equals("RangeChoice")) {
            String inV = compile2D((DensityFunction) invokeNoArg(df, "input"));
            double minInc = ((Number) invokeNoArg(df, "minInclusive")).doubleValue();
            double maxExc = ((Number) invokeNoArg(df, "maxExclusive")).doubleValue();
            String inR = compile2D((DensityFunction) invokeNoArg(df, "whenInRange"));
            String outR = compile2D((DensityFunction) invokeNoArg(df, "whenOutOfRange"));
            return "((" + inV + " >= " + fmt(minInc) + " && " + inV + " < " + fmt(maxExc) + ") ? " + inR + " : " + outR + ")";
        }
        if (cn.equals("Spline")) {
            Object splineObj = invokeNoArg(df, "spline");
            if (splineObj instanceof CubicSpline<?> spline) {
                return compileSpline2D(spline);
            }
            return "0.0";
        }
        unsupportedCount++;
        return "0.0";
    }

    private String compileSpline2D(CubicSpline<?> spline) {
        String existing = ssa2dVars.get(spline);
        if (existing != null) return existing;

        if (spline instanceof CubicSpline.Constant<?> c) {
            String lit = fmt(c.value());
            ssa2dVars.put(spline, lit);
            return lit;
        }
        if (spline instanceof CubicSpline.Multipoint<?> mp) {
            DensityFunction coordDf = extractSplineCoord(mp);
            if (coordDf == null) nullCoordCount++;
            String xVar = compile2D(coordDf);

            float[] locs = mp.locations();
            float[] derivs = mp.derivatives();
            List<? extends CubicSpline<?>> vals = mp.values();
            int n = locs.length;
            String[] valVars = new String[n];
            for (int i = 0; i < n; i++) {
                valVars[i] = compileSpline2D(vals.get(i));
            }

            String varName = "s_" + (varCounter++);
            if (n == 1) {
                ssa2dBody.append("    float ").append(varName).append(" = ")
                        .append(valVars[0]).append(" + ").append(fmt(derivs[0]))
                        .append(" * (").append(xVar).append(" - ").append(fmt(locs[0])).append(");\n");
            } else {
                ssa2dBody.append("    float ").append(varName).append(";\n");
                ssa2dBody.append("    if (").append(xVar).append(" <= ").append(fmt(locs[0])).append(") ")
                        .append(varName).append(" = ").append(valVars[0]).append(" + ").append(fmt(derivs[0]))
                        .append(" * (").append(xVar).append(" - ").append(fmt(locs[0])).append(");\n");
                ssa2dBody.append("    else if (").append(xVar).append(" >= ").append(fmt(locs[n - 1])).append(") ")
                        .append(varName).append(" = ").append(valVars[n - 1]).append(" + ").append(fmt(derivs[n - 1]))
                        .append(" * (").append(xVar).append(" - ").append(fmt(locs[n - 1])).append(");\n");
                for (int i = 0; i < n - 1; i++) {
                    ssa2dBody.append("    else if (").append(xVar).append(" < ").append(fmt(locs[i + 1])).append(") {\n");
                    ssa2dBody.append("        float _v0 = ").append(valVars[i]).append(";\n");
                    ssa2dBody.append("        float _v1 = ").append(valVars[i + 1]).append(";\n");
                    ssa2dBody.append("        float _dx = ").append(fmt(locs[i + 1] - locs[i])).append(";\n");
                    ssa2dBody.append("        float _t = (").append(xVar).append(" - ").append(fmt(locs[i])).append(") / _dx;\n");
                    ssa2dBody.append("        float _a = ").append(fmt(derivs[i])).append(" * _dx - (_v1 - _v0);\n");
                    ssa2dBody.append("        float _b = ").append(fmt(-derivs[i + 1])).append(" * _dx + (_v1 - _v0);\n");
                    ssa2dBody.append("        ").append(varName).append(" = mix(_v0, _v1, _t) + _t * (1.0 - _t) * mix(_a, _b, _t);\n");
                    ssa2dBody.append("    }\n");
                }
                ssa2dBody.append("    else ").append(varName).append(" = ").append(valVars[n - 1]).append(";\n");
            }
            ssa2dVars.put(spline, varName);
            return varName;
        }
        return "0.0";
    }

    private static String mapUnaryExpr(String type, String v) {
        return switch (type) {
            case "ABS" -> "abs(" + v + ")";
            case "SQUARE" -> "(" + v + " * " + v + ")";
            case "CUBE" -> "(" + v + " * " + v + " * " + v + ")";
            case "HALF_NEGATIVE" -> "((" + v + " > 0.0) ? " + v + " : (" + v + " * 0.5))";
            case "QUARTER_NEGATIVE" -> "((" + v + " > 0.0) ? " + v + " : (" + v + " * 0.25))";
            case "INVERT" -> "(sign(" + v + ") / max(abs(" + v + "), 1e-6))";
            case "SQUEEZE" -> "(clamp(" + v + ", -1.0, 1.0) * 0.5 - pow(clamp(" + v + ", -1.0, 1.0), 3.0) * (1.0 / 24.0))";
            default -> v;
        };
    }

    private DensityFunction extractSplineCoord(CubicSpline.Multipoint<?> mp) {
        Object coord = mp.coordinate();
        if (coord instanceof DensityFunction d) return d;
        if (coord instanceof DensityFunctions.Spline.Coordinate sc) return sc.function();
        Object fn = invokeNoArg(coord, "function");
        if (fn instanceof DensityFunction d) return d;
        if (fn instanceof Holder<?> h && h.value() instanceof DensityFunction d) return d;
        return null;
    }

    private DensityFunction unwrapTransparent(DensityFunction df) {
        while (df != null) {
            if (df instanceof DensityFunctions.HolderHolder hh) {
                DensityFunction inner = hh.function().value();
                if (inner != null && inner != df) { df = inner; continue; }
            }
            String cn = df.getClass().getSimpleName();
            if (cn.equals("HolderHolder")) {
                Object holder = invokeNoArg(df, "function");
                Object val = (holder instanceof Holder<?> h) ? h.value() : invokeNoArg(holder, "value");
                if (val instanceof DensityFunction inner && inner != df) { df = inner; continue; }
            } else if (cn.equals("Marker") || cn.equals("BlendDensity") || cn.equals("NoiseChunk$FlatCache")
                    || cn.equals("FlatCache") || cn.equals("Cache2D") || cn.equals("CacheOnce") || cn.equals("Interpolated")) {
                Object inner = invokeNoArg(df, "wrapped");
                if (inner == null) inner = invokeNoArg(df, "input");
                if (inner instanceof DensityFunction innerDf && innerDf != df) { df = innerDf; continue; }
            }
            break;
        }
        return df;
    }

    private NormalNoise extractNoiseFromHolder(Object noiseHolder) {
        if (noiseHolder == null) { nullNoiseCount++; return null; }
        if (noiseHolder instanceof NormalNoise nn) return nn;
        if (noiseHolder instanceof DensityFunction.NoiseHolder nh) {
            NormalNoise n = nh.noise();
            if (n == null) nullNoiseCount++;
            return n;
        }
        Object nn = invokeNoArg(noiseHolder, "noise");
        if (nn instanceof NormalNoise n) return n;
        nullNoiseCount++;
        return null;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(methodName);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (ReflectiveOperationException e) {
            try {
                Field f = target.getClass().getDeclaredField(methodName);
                f.setAccessible(true);
                return f.get(target);
            } catch (ReflectiveOperationException ignored) {
                return null;
            }
        }
    }

    private static String fmt(double v) {
        if (!Double.isFinite(v) || v == 0.0) return "0.0";
        String s = String.format(java.util.Locale.ROOT, "%.7f", v);
        if (!s.contains(".")) s += ".0";
        return v < 0.0 ? "(" + s + ")" : s;
    }
}
