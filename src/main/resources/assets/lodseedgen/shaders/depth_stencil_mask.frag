#version 460 core

// Stage [2] Depth-Stencil Masking Pass:
// Stamps stencil = 0 and depth = NEAR wherever Zone 1 real Minecraft terrain already wrote depth,
// allowing hardware early-stencil rejection of all occluded LOD pixels.
layout(binding = 0) uniform sampler2D uMcDepth;

uniform int uReverseZ;

in vec2 vUv;

void main() {
    float d = texture(uMcDepth, vUv).r;
    bool isSky = (uReverseZ != 0) ? (d <= 0.000001) : (d >= 0.999999);
    if (isSky) {
        discard; // Leave stencil = 1 and depth = FAR for LOD rendering
    }
    gl_FragDepth = (uReverseZ != 0) ? 1.0 : 0.0;
}
