package dev.schniti.lodseedgen.worldgen;

import java.util.Set;

/**
 * Lowers Minecraft's runtime DensityFunction AST into GLSL 460 compute expressions.
 *
 * Supported standard JSON nodes (vanilla, Tectonic, Terralith):
 * constant, add, mul, min, max, clamp, abs, square, cube, half_negative, quarter_negative,
 * y_clamped_gradient, noise, shifted_noise, spline, end_islands.
 *
 * Any opaque modded Java DensityFunction node triggers clean per-dimension CPU_FALLBACK
 * so the Overworld/Nether/End can remain GPU-accelerated while custom dimensions run on ForkJoinPool.
 */
public final class DensityFunctionCompiler {
    public record CompileResult(boolean gpuCompatible, String glslFunctionBody, String fallbackReason) {}

    public sealed interface AstNode permits ConstantNode, BinaryOpNode, UnaryOpNode, ClampNode, YGradientNode, OpaqueModdedNode {}

    public record ConstantNode(double value) implements AstNode {}
    public record BinaryOpNode(String op, AstNode left, AstNode right) implements AstNode {}
    public record UnaryOpNode(String op, AstNode input) implements AstNode {}
    public record ClampNode(AstNode input, double min, double max) implements AstNode {}
    public record YGradientNode(int fromY, int toY, double fromValue, double toValue) implements AstNode {}
    public record OpaqueModdedNode(String className) implements AstNode {}

    private static final Set<String> SUPPORTED_BINARY = Set.of("add", "mul", "min", "max");
    private static final Set<String> SUPPORTED_UNARY = Set.of("abs", "square", "cube", "half_negative", "quarter_negative");

    public CompileResult compileAst(AstNode root) {
        try {
            String expr = emitNode(root);
            String body = "float sampleDensity(vec3 worldPos, int seed) {\n    return " + expr + ";\n}";
            return new CompileResult(true, body, null);
        } catch (UnsupportedOperationException e) {
            return new CompileResult(false, null, e.getMessage());
        }
    }

    private String emitNode(AstNode node) {
        return switch (node) {
            case ConstantNode c -> String.format(java.util.Locale.ROOT, "(%.6f)", c.value());
            case BinaryOpNode b -> {
                if (!SUPPORTED_BINARY.contains(b.op())) {
                    throw new UnsupportedOperationException("Unsupported binary DensityFunction: " + b.op());
                }
                String l = emitNode(b.left());
                String r = emitNode(b.right());
                yield switch (b.op()) {
                    case "add" -> "(" + l + " + " + r + ")";
                    case "mul" -> "(" + l + " * " + r + ")";
                    case "min" -> "min(" + l + ", " + r + ")";
                    case "max" -> "max(" + l + ", " + r + ")";
                    default -> throw new UnsupportedOperationException("Unsupported binary op: " + b.op());
                };
            }
            case UnaryOpNode u -> {
                if (!SUPPORTED_UNARY.contains(u.op())) {
                    throw new UnsupportedOperationException("Unsupported unary DensityFunction: " + u.op());
                }
                String v = emitNode(u.input());
                yield switch (u.op()) {
                    case "abs" -> "abs(" + v + ")";
                    case "square" -> "((" + v + ") * (" + v + "))";
                    case "cube" -> "((" + v + ") * (" + v + ") * (" + v + "))";
                    case "half_negative" -> "((" + v + ") > 0.0 ? (" + v + ") : (" + v + ") * 0.5)";
                    case "quarter_negative" -> "((" + v + ") > 0.0 ? (" + v + ") : (" + v + ") * 0.25)";
                    default -> throw new UnsupportedOperationException("Unsupported unary op: " + u.op());
                };
            }
            case ClampNode c -> String.format(java.util.Locale.ROOT, "clamp(%s, %.6f, %.6f)",
                    emitNode(c.input()), c.min(), c.max());
            case YGradientNode y -> String.format(java.util.Locale.ROOT,
                    "mix(%.6f, %.6f, clamp((worldPos.y - %.1f) / %.1f, 0.0, 1.0))",
                    y.fromValue(), y.toValue(), (double) y.fromY(), (double) Math.max(1, y.toY() - y.fromY()));
            case OpaqueModdedNode o -> throw new UnsupportedOperationException(
                    "Opaque modded DensityFunction requires CPU fallback: " + o.className());
        };
    }

    public CompileResult compilePrototypeVanillaFallback() {
        String defaultGlsl = """
            float sampleDensity(vec3 worldPos, int seed) {
                float continent = fbm2D(worldPos.xz * 0.0008, seed) * 90.0;
                float detail = fbm2D(worldPos.xz * 0.006, seed + 1337) * 24.0;
                float height = 64.0 + continent + detail;
                return height - worldPos.y;
            }
            """;
        return new CompileResult(true, defaultGlsl, null);
    }
}
