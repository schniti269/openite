#version 460 core

// Stage [7] Final Composite & Depth Reprojection Blit:
// Unprojects LOD depth via inv(lodMVP) -> view space -> reprojects into vanilla MVP,
// clamped just inside NDC_FAR to avoid far-plane clipping.
layout(binding = 0) uniform sampler2D uLodColor;
layout(binding = 1) uniform sampler2D uLodDepth;

uniform mat4 uInvLodViewProj;
uniform mat4 uVanillaViewProj;
uniform int uReverseZ;

in vec2 vUv;
out vec4 fragColor;

void main() {
    float lodDepth = texture(uLodDepth, vUv).r;
    bool isFar = (uReverseZ != 0) ? (lodDepth <= 0.000001) : (lodDepth >= 0.999999);
    if (isFar) {
        discard;
    }

    vec4 lodCol = texture(uLodColor, vUv);
    if (lodCol.a <= 0.001) {
        discard;
    }

    vec4 ndc = vec4(vUv * 2.0 - 1.0, lodDepth * 2.0 - 1.0, 1.0);
    vec4 worldRel = uInvLodViewProj * ndc;
    worldRel /= max(worldRel.w, 1e-6);

    vec4 vanClip = uVanillaViewProj * vec4(worldRel.xyz, 1.0);
    float vanNdcZ = vanClip.z / max(vanClip.w, 1e-6);
    float reprojDepth = vanNdcZ * 0.5 + 0.5;

    // Clamp just inside the far plane so sky/clouds compose cleanly
    gl_FragDepth = (uReverseZ != 0)
        ? clamp(reprojDepth, 0.0001, 1.0)
        : clamp(reprojDepth, 0.0, 0.9999);

    fragColor = lodCol;
}
