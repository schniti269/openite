#version 460 core
#include "include/lod_common.glsl"

// Path B (Iris Shaders ON + automatic AMD/Intel OpenGL 4.6 fallback):
// Zero-VBO glMultiDrawElementsIndirect vertex shader expanding packed 64-bit quads
// via quadIndex = gl_VertexID >> 2 and cornerIndex = gl_VertexID & 3.
layout(std430, binding = 0) readonly buffer BrickMetaBuffer {
    BrickGpuMeta bricks[];
};

layout(std430, binding = 1) readonly buffer PageTableBuffer {
    uint pageTable[];
};

layout(std430, binding = 2) readonly buffer QuadPool {
    uint64_t quads[];
};

layout(std430, binding = 3) readonly buffer MaterialPalette {
    uint64_t materials[];
};

uniform mat4 uViewProj;
uniform vec3 uCameraPos;

out vec3 vColor;
out vec3 vWorldPos;
out float vEmissive;
out float vDistChunks;
flat out uint vFace;
flat out uint vLight;
flat out uint vFlags;
flat out uint vMatId;
flat out uint vTintFlags;

void main() {
    uint brickIdx = uint(gl_BaseInstance);
    uint quadIdxInBrick = uint(gl_VertexID) >> 2u;
    uint cornerIdx = uint(gl_VertexID) & 3u;

    BrickGpuMeta b = bricks[brickIdx];
    uint pageIdx = pageTable[b.pageAndCounts.x + (quadIdxInBrick / QUADS_PER_PAGE)];
    uint64_t q = quads[pageIdx * QUADS_PER_PAGE + (quadIdxInBrick % QUADS_PER_PAGE)];

    uint face = unpackQuadFace(q);
    uvec2 sz = unpackQuadSize(q);
    uvec3 pos = unpackQuadPos(q);
    uint matId = unpackQuadMatId(q);
    uint light = unpackQuadLight(q);
    uint flags = unpackQuadFlags(q);

    uint64_t mat = materials[matId];
    float voxelSize = float(1 << b.originAndLod.w);
    vec3 localPos = expandQuadCorner(face, pos, sz, cornerIdx) * voxelSize;
    vec3 worldRel = (vec3(b.originAndLod.xyz) - uCameraPos) + localPos;

    gl_Position = uViewProj * vec4(worldRel, 1.0);
    vColor = unpackMaterialAlbedo(mat).rgb;
    vWorldPos = vec3(b.originAndLod.xyz) + localPos;
    vEmissive = unpackMaterialEmissive(mat);
    vDistChunks = length(worldRel.xz) * (1.0 / 16.0);
    vFace = face;
    vLight = light;
    vFlags = flags;
    vMatId = matId;
    vTintFlags = unpackMaterialTintFlags(mat);
}
