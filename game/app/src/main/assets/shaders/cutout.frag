#version 310 es
precision highp float;

in vec2 vTileUv;
in vec4 vTileRect;
in float vShade;
in float vLightBiased;
in vec3 vNormal;
in vec3 vColor;
in float vFogDist;

uniform sampler2D uTexture;
uniform vec3 uSunDir;
uniform int uFogEnabled;
uniform float uFogStart;
uniform float uFogEnd;
uniform vec3 uFogColor;
uniform float uLodBias;
uniform int uIsLayer2;
uniform int uLayer2LightMode;

out vec4 fragColor;

void main() {
    vec2 tileSpan = vTileRect.zw - vTileRect.xy;
    vec2 halfTexel = vec2(0.5 / 128.0) / max(tileSpan, vec2(1e-5));
    vec2 wrappedUv = vTileUv - max(ceil(vTileUv) - 1.0, 0.0);
    vec2 atlasUv = mix(vTileRect.xy, vTileRect.zw, clamp(wrappedUv, halfTexel, 1.0 - halfTexel));
    float lodScale = exp2(uLodBias);
    vec2 dx = dFdx(vTileUv) * tileSpan * lodScale;
    vec2 dy = dFdy(vTileUv) * tileSpan * lodScale;

    vec4 texColor = textureGrad(uTexture, atlasUv, dx, dy);
    if (texColor.a < 0.01) {
        discard;
    }

    vec3 norm = normalize(vNormal);
    vec3 sun = normalize(uSunDir);
    float sunDiff = (uIsLayer2 != 0 && uLayer2LightMode == 1) ? 0.22 : (max(dot(norm, sun), 0.0) * 0.45);
    float ambient = 0.55;
    float voxelLight = clamp(vLightBiased / 32.0, 0.0, 1.0);

    float totalLight = (ambient + sunDiff) * vShade * voxelLight;
    vec3 tintedTexRgb = texColor.rgb * vColor;
    vec3 litColor = tintedTexRgb * totalLight;
    if (uFogEnabled != 0) {
        float fogFactor = clamp((vFogDist - uFogStart) / max(1.0, uFogEnd - uFogStart), 0.0, 1.0);
        litColor = mix(litColor, uFogColor, fogFactor);
    }

    fragColor = vec4(litColor, 1.0);
}
