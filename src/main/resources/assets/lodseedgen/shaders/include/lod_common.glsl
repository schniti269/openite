// Shared GLSL 460 contract for compute, greedy mesher, culling, mesh shader (Path A), and indirect vertex shader (Path B).

#extension GL_ARB_gpu_shader_int64 : enable

const uint BRICK_DIM = 32u;
const uint BRICK_VOXELS = 32768u; // 32 * 32 * 32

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

// --- Tunable LOD Curve (exact mirror of LodZonePolicy.computeTargetLod) ---
int computeTargetLod(float distChunks, float rFullChunks, float sharpnessK) {
    if (distChunks <= rFullChunks) {
        return 0;
    }
    float raw = sharpnessK * log2(distChunks / rFullChunks) + 1.0;
    return clamp(int(floor(raw)), 1, 5);
}

// --- Directional Face Shading (Glue System #2) ---
float getDirectionalShade(uint face) {
    const float shades[6] = float[6](0.50, 1.00, 0.80, 0.80, 0.60, 0.60);
    return shades[min(face, 5u)];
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
