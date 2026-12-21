package dev.schniti.lodseedgen.worldgen;

/**
 * Prototype concept for lowering Minecraft's runtime DensityFunction AST into GLSL code.
 *
 * Why this exists:
 * Hardcoding vanilla noise in GLSL breaks modded terrain (Tectonic, Terralith, etc.).
 * By walking the loaded NoiseRouter / DensityFunction graph once on world load and emitting
 * a generated GLSL include, the GPU compute shader can evaluate custom datapack terrain.
 *
 * Fallback contingency:
 * If an unsupported modded DensityFunction node is encountered, mark the world as
 * CPU_FALLBACK and sample terrain on a ForkJoinPool thread pool (like Voxy SeedGen),
 * uploading only the resulting 32x32x32 voxel bricks to the GPU SSBO.
 */
public final class DensityFunctionCompiler {
    public record CompileResult(boolean gpuCompatible, String glslFunctionBody, String fallbackReason) {}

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
