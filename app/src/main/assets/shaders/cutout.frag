#version 310 es
precision highp float;

in vec2 vTileUv;
in vec4 vTileRect;
in float vShade;
in float vLightBiased;
in vec3 vNormal;
in vec3 vColor;

uniform sampler2D uTexture;
uniform vec3 uSunDir;

out vec4 fragColor;

void main() {
    vec2 tileSpan = vTileRect.zw - vTileRect.xy;
    vec2 wrappedUv = vTileUv - max(ceil(vTileUv) - 1.0, 0.0);
    vec2 atlasUv = mix(vTileRect.xy, vTileRect.zw, clamp(wrappedUv, 0.0, 1.0));
    vec2 dx = dFdx(vTileUv) * tileSpan;
    vec2 dy = dFdy(vTileUv) * tileSpan;

    vec4 texColor = textureGrad(uTexture, atlasUv, dx, dy);
    if (texColor.a < 0.01) {
        discard;
    }

    vec3 norm = normalize(vNormal);
    vec3 sun = normalize(uSunDir);
    float sunDiff = max(dot(norm, sun), 0.0) * 0.45;
    float ambient = 0.55;
    float voxelLight = clamp(vLightBiased / 32.0, 0.0, 1.0);

    float totalLight = (ambient + sunDiff) * vShade * voxelLight;
    vec3 tintedTexRgb = texColor.rgb * vColor;
    vec3 litColor = tintedTexRgb * totalLight;

    fragColor = vec4(litColor, 1.0);
}
