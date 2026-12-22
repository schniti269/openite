#version 460 core
#include "include/lod_common.glsl"

in PerVertexData {
    vec3 color;
    vec3 worldPos;
    float emissive;
    float distChunks;
    flat uint face;
    flat uint light;
    flat uint flags;
    flat uint matId;
    flat uint tintFlags;
} v_in;

layout(std430, binding = 4) readonly buffer MaterialUvTable {
    vec4 matUvs[];
};

layout(binding = 0) uniform sampler2D uMcDepth;
layout(binding = 1) uniform sampler2D uHandoffMask;
layout(binding = 2) uniform sampler2D uBlockAtlas;

uniform float uRSimChunks;
uniform float uRMaxChunks;
uniform float uDitherWidth;
uniform vec3 uFogColor;
uniform vec3 uCameraPos;
uniform vec2 uViewportSize;
uniform int uTranslucentPass;
uniform int uDebugHighlight;
uniform int uReverseZ;

out vec4 fragColor;

void main() {
    // Debug mode [P]: show EVERY rendered LOD quad in bright neon yellow with zero fog/discard
    // so exact LOD coverage and alignment are immediately visible.
    if (uDebugHighlight != 0) {
        fragColor = vec4(1.0, 0.95, 0.0, 1.0);
        return;
    }

    // Per-chunk handoff mask: yield pixel-for-pixel to every actually-loaded real Minecraft chunk
    ivec2 chunkCoord = ivec2(floor(v_in.worldPos.xz * (1.0 / 16.0)));
    float chunkLoaded = texelFetch(uHandoffMask, chunkCoord & 127, 0).r;
    if (chunkLoaded > 0.5) {
        discard;
    }

    // Sky-only guard: sample Iris/MC terrain depth at normalized screen UV (safe even under TAAU scaling!)
    vec2 screenUv = gl_FragCoord.xy / max(uViewportSize, vec2(1.0));
    ivec2 depthCoord = clamp(ivec2(screenUv * vec2(textureSize(uMcDepth, 0))), ivec2(0), textureSize(uMcDepth, 0) - ivec2(1));
    float mcDepth = texelFetch(uMcDepth, depthCoord, 0).r;
    bool isSky = (uReverseZ != 0) ? (mcDepth <= 0.0001 || mcDepth >= 0.9999) : (mcDepth >= 0.9999);
    if (!isSky) {
        discard;
    }

    // Sample REAL Minecraft blocks.png-atlas texture (tiled at 1x1 block scale with mipmapping!)
    vec3 texturedColor = v_in.color;
    vec4 uvRect = matUvs[min(v_in.matId, 1023u)];
    if (uvRect.z > 0.00001 && uvRect.w > 0.00001) {
        vec2 tileUv = (v_in.face <= 1u) ? fract(v_in.worldPos.xz)
                    : ((v_in.face <= 3u) ? fract(v_in.worldPos.xy) : fract(v_in.worldPos.zy));
        vec2 atlasUv = uvRect.xy + (0.04 + 0.92 * tileUv) * uvRect.zw;
        vec3 texRgb = texture(uBlockAtlas, atlasUv).rgb;
        texturedColor = ((v_in.tintFlags & 3u) != 0u) ? (texRgb * v_in.color * 1.10) : texRgb;
    }

    // Photon-matched linear-space daylight shading + subtle contrast + specular water sun-glint
    vec3 n = faceNormal(v_in.face);
    vec3 sunDir = normalize(vec3(0.42, 0.78, 0.46));
    vec3 viewDir = normalize(uCameraPos - v_in.worldPos);
    float ndotl = max(dot(n, sunDir), 0.0);
    float wrap = clamp(dot(n, sunDir) * 0.35 + 0.65, 0.0, 1.0);
    vec3 sunLight = vec3(1.12, 1.02, 0.88) * (ndotl * 0.58 + wrap * 0.18);
    vec3 skyAmbient = vec3(0.36, 0.46, 0.60) * (0.60 + 0.40 * max(n.y, 0.0));
    vec3 albedoLin = pow(max(texturedColor, vec3(0.001)), vec3(2.2));
    vec3 litLin = albedoLin * max(sunLight + skyAmbient, vec3(v_in.emissive));

    if ((v_in.flags & 1u) != 0u) {
        float fresnel = pow(1.0 - max(dot(n, viewDir), 0.0), 4.0);
        vec3 halfVec = normalize(sunDir + viewDir);
        float spec = pow(max(dot(n, halfVec), 0.0), 96.0) * 0.85;
        vec3 deepWaterLin = vec3(0.012, 0.036, 0.075);
        vec3 skyReflLin = pow(uFogColor, vec3(2.2)) * 0.92;
        litLin = mix(deepWaterLin, skyReflLin, clamp(fresnel * 0.88 + 0.06, 0.0, 1.0)) + vec3(1.0, 0.95, 0.85) * spec;
    }

    vec3 lit = pow(litLin / (litLin + vec3(0.45)), vec3(1.0 / 2.2)) * 1.12;
    float aerial = clamp((v_in.distChunks - uRSimChunks * 0.6) / max(1.0, uRMaxChunks * 0.65), 0.0, 0.82);
    aerial = aerial * (2.0 - aerial);
    vec3 finalColor = mix(lit, uFogColor, aerial);

    float outAlpha = (uTranslucentPass != 0 || (v_in.flags & 1u) != 0u) ? 0.72 : 1.0;
    fragColor = vec4(finalColor, outAlpha);
}
