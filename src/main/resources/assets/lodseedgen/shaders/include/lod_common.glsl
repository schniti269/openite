// Shared GLSL 460 contract for compute, greedy mesher, culling, mesh shader (Path A),
// and zero-VBO indirect vertex shader (Path B). Clean-room MIT implementation.

#extension GL_ARB_gpu_shader_int64 : enable

const uint BRICK_DIM = 32u;
const uint BRICK_VOXELS = 32768u; // 32 * 32 * 32
const uint QUADS_PER_PAGE = 256u; // 256 * 8 bytes = 2048 bytes (2 KB page)

// Quantized brick storage layout (AWQ/GPTQ pattern):
// Each brick slot holds:
//   - 16-entry uint16 palette (32 bytes = 8 uint32 words)
//   - 4-bit packed voxel indices (32768 * 4 bits = 16,384 bytes = 4096 uint32 words)
// Total per 4-bit brick: 4104 uint32 words (~16.03 KB instead of 128 KB).
// Header word bit 31 flags 8-bit spill mode when unique materials > 16.
const uint BRICK_PALETTE_WORDS = 8u;
const uint BRICK_INDEX_WORDS_4BIT = 4096u;
const uint BRICK_STRIDE_WORDS_4BIT = BRICK_PALETTE_WORDS + BRICK_INDEX_WORDS_4BIT; // 4104 words

// Bucket IDs for directional face culling and translucent sorting:
//   0 = Translucent (water, ice, glass)
//   1 = Down (-Y), 2 = Up (+Y), 3 = North (-Z), 4 = South (+Z), 5 = West (-X), 6 = East (+X)
//   7 = Double-sided / foliage / skirts
const uint BUCKET_TRANSLUCENT = 0u;
const uint BUCKET_DOUBLE_SIDED = 7u;
const uint NUM_BUCKETS = 8u;

// --- 64-Bit Packed Quad Format (8 bytes per quad, 256 quads = 2 KB page) ---
// Bits  0..2 : face (0=Down, 1=Up, 2=North, 3=South, 4=West, 5=East)
// Bits  3..7 : width - 1  (1..32)
// Bits  8..12: height - 1 (1..32)
// Bits 13..17: localX (0..31)
// Bits 18..22: localY (0..31)
// Bits 23..27: localZ (0..31)
// Bits 28..43: materialId (16-bit index into MaterialPalette SSBO)
// Bits 44..52: biomeId (9-bit biome tint index)
// Bits 53..60: packedLight (4-bit sky + 4-bit block/emissive)
// Bits 61..63: flags (bit 0 = translucent, bit 1 = double-sided, bit 2 = skirt)

uint64_t packLodQuad(uint face, uint w, uint h, uvec3 pos, uint matId, uint biomeId, uint light, uint flags) {
    uint64_t q = uint64_t(face & 7u);
    q |= uint64_t((w - 1u) & 31u) << 3ul;
    q |= uint64_t((h - 1u) & 31u) << 8ul;
    q |= uint64_t(pos.x & 31u)    << 13ul;
    q |= uint64_t(pos.y & 31u)    << 18ul;
    q |= uint64_t(pos.z & 31u)    << 23ul;
    q |= uint64_t(matId & 65535u) << 28ul;
    q |= uint64_t(biomeId & 511u) << 44ul;
    q |= uint64_t(light & 255u)   << 53ul;
    q |= uint64_t(flags & 7u)     << 61ul;
    return q;
}

uint unpackQuadFace(uint64_t q)     { return uint(q & 7ul); }
uvec2 unpackQuadSize(uint64_t q)    { return uvec2(uint((q >> 3ul) & 31ul) + 1u, uint((q >> 8ul) & 31ul) + 1u); }
uvec3 unpackQuadPos(uint64_t q)     { return uvec3(uint((q >> 13ul) & 31ul), uint((q >> 18ul) & 31ul), uint((q >> 23ul) & 31ul)); }
uint unpackQuadMatId(uint64_t q)    { return uint((q >> 28ul) & 65535ul); }
uint unpackQuadBiomeId(uint64_t q)  { return uint((q >> 44ul) & 511ul); }
uint unpackQuadLight(uint64_t q)    { return uint((q >> 53ul) & 255ul); }
uint unpackQuadFlags(uint64_t q)    { return uint((q >> 61ul) & 7ul); }

// --- GPU Brick Metadata (std430, 48 bytes per resident brick) ---
struct BrickGpuMeta {
    ivec4 originAndLod;       // xyz = world origin (blocks), w = LOD level (0..5)
    uvec4 pageAndCounts;      // x = firstPageTableIdx, y = totalQuads, z = voxelSlot, w = flags (bit 0 = valid, bit 1 = visible)
    uvec4 provenanceAndTime;  // x = provenance rank (0..5), y = generationEpoch, z = packedFadeStartMs, w = bucketMask
};

// --- GPU Material Palette Entry (std430, 8 bytes per material) ---
// Packed uint64_t:
//   Bits  0..31: RGBA8 average albedo (r=0..7, g=8..15, b=16..23, a=24..31)
//   Bits 32..39: emissive (0..255)
//   Bits 40..47: biomeTintFlags (bit 0 = grass, bit 1 = foliage, bit 2 = water)
//   Bits 48..55: bucketFlags (bit 0 = translucent, bit 1 = double-sided)
//   Bits 56..63: reserved
vec4 unpackMaterialAlbedo(uint64_t m) {
    uint c = uint(m & 0xFFFFFFFFul);
    return vec4(
        float(c & 0xFFu),
        float((c >> 8u) & 0xFFu),
        float((c >> 16u) & 0xFFu),
        float((c >> 24u) & 0xFFu)
    ) * (1.0 / 255.0);
}

float unpackMaterialEmissive(uint64_t m) {
    return float((m >> 32ul) & 0xFFul) * (1.0 / 255.0);
}

uint unpackMaterialTintFlags(uint64_t m) {
    return uint((m >> 40ul) & 0xFFul);
}

uint unpackMaterialBucketFlags(uint64_t m) {
    return uint((m >> 48ul) & 0xFFul);
}

// --- Tunable LOD Curve (exact mirror of LodZonePolicy.computeTargetLod) ---
int computeTargetLod(float distChunks, float rFullChunks, float sharpnessK) {
    if (distChunks <= rFullChunks) {
        return 0;
    }
    float raw = sharpnessK * log2(distChunks / rFullChunks) + 1.0;
    return clamp(int(floor(raw)), 1, 12);
}

// --- Transition Dither Blend Factor ---
float computeDitherAlpha(float distChunks, float boundaryChunks, float blendWidth) {
    if (blendWidth <= 0.001) {
        return distChunks >= boundaryChunks ? 1.0 : 0.0;
    }
    return clamp((distChunks - (boundaryChunks - blendWidth * 0.5)) / blendWidth, 0.0, 1.0);
}

// --- Directional Face Shading (Glue System #2) ---
float getDirectionalShade(uint face) {
    const float shades[6] = float[6](0.50, 1.00, 0.80, 0.80, 0.60, 0.60);
    return shades[min(face, 5u)];
}

// --- Fast Sky + Block + Emissive Lighting (Glue System #2) ---
vec3 applyFastLighting(vec3 albedo, uint face, uint packedLight, float emissive) {
    float sky = float((packedLight >> 4u) & 0xFu) / 15.0;
    float blk = float(packedLight & 0xFu) / 15.0;
    float lit = max(max(sky * 0.92 + 0.08, blk), emissive);
    return albedo * getDirectionalShade(face) * lit;
}

// --- 4x4 Ordered Bayer Dither Matrix for Zone/LOD Transitions (Glue System #3) ---
float bayer4x4(ivec2 fragCoord) {
    const float m[16] = float[16](
         0.0/16.0,  8.0/16.0,  2.0/16.0, 10.0/16.0,
        12.0/16.0,  4.0/16.0, 14.0/16.0,  6.0/16.0,
         3.0/16.0, 11.0/16.0,  1.0/16.0,  9.0/16.0,
        15.0/16.0,  7.0/16.0, 13.0/16.0,  5.0/16.0
    );
    return m[(fragCoord.y & 3) * 4 + (fragCoord.x & 3)];
}

// --- Quad Corner Expansion (shared by Path A mesh shader & Path B indirect vertex shader) ---
// Returns local voxel-space vertex offset for corner 0..3 of a greedy quad.
vec3 expandQuadCorner(uint face, uvec3 pos, uvec2 sz, uint corner) {
    float cu = float((corner == 1u || corner == 2u) ? 1u : 0u);
    float cv = float((corner == 2u || corner == 3u) ? 1u : 0u);
    float w = float(sz.x);
    float h = float(sz.y);
    vec3 p = vec3(pos);

    if (face == 0u) return p + vec3(cu * w, 0.0, cv * h);                // Down (-Y) CCW
    if (face == 1u) return p + vec3(cu * w, 1.0, (1.0 - cv) * h);        // Up (+Y) CCW
    if (face == 2u) return p + vec3((1.0 - cu) * w, cv * h, 0.0);        // North (-Z) CCW
    if (face == 3u) return p + vec3(cu * w, cv * h, 1.0);                // South (+Z) CCW
    if (face == 4u) return p + vec3(0.0, cv * h, cu * w);                // West (-X) CCW
    return p + vec3(1.0, cv * h, (1.0 - cu) * w);                        // East (+X) CCW
}

vec3 faceNormal(uint face) {
    const vec3 n[6] = vec3[6](
        vec3( 0.0, -1.0,  0.0),
        vec3( 0.0,  1.0,  0.0),
        vec3( 0.0,  0.0, -1.0),
        vec3( 0.0,  0.0,  1.0),
        vec3(-1.0,  0.0,  0.0),
        vec3( 1.0,  0.0,  0.0)
    );
    return n[min(face, 5u)];
}
