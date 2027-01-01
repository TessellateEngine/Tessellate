package com.nitrous.tessellate.world

import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Computed atmospheric sky + fog state driven by day/night cycle and render distance.
 * Fog color tracks the skybox horizon color so chunk edges and Layer 1→2→3 seams blend seamlessly.
 */
data class SkyFogState(
    val sunDirX: Float,
    val sunDirY: Float,
    val sunDirZ: Float,
    val zenithR: Float,
    val zenithG: Float,
    val zenithB: Float,
    val horizonR: Float,
    val horizonG: Float,
    val horizonB: Float,
    val fogStartBlocks: Float,
    val fogEndBlocks: Float,
    val seamFadeStartBlocks: Float,
    val seamFadeEndBlocks: Float,
    val fogEnabled: Boolean
)

/**
 * TDD-035.6 §2 & §3:
 * - Procedural skybox (sun, day/night cycle, clouds, horizon gradient) providing the horizon for fog.
 * - Cheap per-fragment distance fog blending render-distance cutoff and layer seams into horizon color.
 * - Capability-detected `gl_ClipDistance` hardware vertex clipping for LOD near-clip radius,
 *   with honest shader-side fragment-discard fallback when `GL_EXT_clip_cull_distance` is unavailable.
 * - Dithered Bayer 4×4 fade at Layer 1→2→3 seams.
 */
class SkyboxAndFogRenderer(
    private val backend: GraphicsBackend
) {
    private var skyShader: Shader? = null
    private var skyVao: Int = 0
    private var skyVbo: Int = 0

    @Volatile
    var clipDistanceSupported: Boolean = false
        private set

    @Volatile
    var lastState: SkyFogState = computeState(
        timeOfDayNormalized = 0.25f,
        fogEnabled = true,
        renderDistanceChunks = 4,
        distantViewEnabled = true,
        distantViewDistanceChunks = 64
    )
        private set

    var lastLodVertexShader: String = buildLodVertexShader(false)
        private set
    var lastLodFragmentShader: String = buildLodFragmentShader(false)
        private set

    @Volatile
    var skyboxRenderCount: Long = 0L
        private set

    fun initGl() {
        release()
        clipDistanceSupported = detectClipDistanceSupport(backend)
        lastLodVertexShader = buildLodVertexShader(clipDistanceSupported)
        lastLodFragmentShader = buildLodFragmentShader(clipDistanceSupported)

        val shader = Shader(SKYBOX_VERTEX_SHADER, SKYBOX_FRAGMENT_SHADER, backend)
        if (shader.compile()) {
            skyShader = shader
        }
        skyVao = backend.createVertexArray()
        skyVbo = backend.createBuffer()
        if (skyVao != 0 && skyVbo != 0) {
            // Fullscreen triangle covering clip space with zero index buffer overhead
            val verts = floatArrayOf(
                -1f, -1f,
                3f, -1f,
                -1f, 3f
            )
            val buf = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            buf.put(verts).position(0)
            backend.bindVertexArray(skyVao)
            backend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, skyVbo)
            backend.uploadBuffer(GlConstants.GL_ARRAY_BUFFER, buf, GlConstants.GL_STATIC_DRAW)
            backend.enableVertexAttribArray(0)
            backend.vertexAttribPointer(0, 2, GlConstants.GL_FLOAT, false, 8, 0)
            backend.bindVertexArray(0)
        }
    }

    fun updateState(
        timeOfDayNormalized: Float,
        fogEnabled: Boolean,
        renderDistanceChunks: Int,
        distantViewEnabled: Boolean,
        distantViewDistanceChunks: Int,
        effectiveHorizonChunks: Int = renderDistanceChunks
    ): SkyFogState {
        val next = computeState(
            timeOfDayNormalized = timeOfDayNormalized,
            fogEnabled = fogEnabled,
            renderDistanceChunks = renderDistanceChunks,
            distantViewEnabled = distantViewEnabled,
            distantViewDistanceChunks = distantViewDistanceChunks,
            effectiveHorizonChunks = effectiveHorizonChunks
        )
        lastState = next
        return next
    }

    private val rotViewScratch = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

    @Volatile
    var lastViewMatrixTranslationStripped: Boolean = false
        private set

    fun renderSkybox(
        state: SkyFogState = lastState,
        cloudTimeSeconds: Float = 0f,
        fovDeg: Float = 60f,
        cameraYawDeg: Float = 0f,
        cameraPitchDeg: Float = 0f,
        viewMatrix: FloatArray? = null
    ) {
        val shader = skyShader ?: return
        if (shader.programId == 0 || skyVao == 0) return

        // Enforce strictly rotation-only view matrix (translation stripped) so sky stays at infinity (TDD-036 §2)
        if (viewMatrix != null && viewMatrix.size >= 16) {
            System.arraycopy(viewMatrix, 0, rotViewScratch, 0, 16)
        } else {
            val yawRad = (cameraYawDeg * (PI / 180.0))
            val pitchRad = (cameraPitchDeg * (PI / 180.0))
            val cy = cos(yawRad).toFloat()
            val sy = sin(yawRad).toFloat()
            val cp = cos(pitchRad).toFloat()
            val sp = sin(pitchRad).toFloat()
            rotViewScratch[0] = cy;       rotViewScratch[4] = 0f;  rotViewScratch[8] = sy;       rotViewScratch[12] = 0f
            rotViewScratch[1] = sy * sp;  rotViewScratch[5] = cp;  rotViewScratch[9] = -cy * sp; rotViewScratch[13] = 0f
            rotViewScratch[2] = -sy * cp; rotViewScratch[6] = sp;  rotViewScratch[10] = cy * cp; rotViewScratch[14] = 0f
            rotViewScratch[3] = 0f;       rotViewScratch[7] = 0f;  rotViewScratch[11] = 0f;      rotViewScratch[15] = 1f
        }
        rotViewScratch[12] = 0f
        rotViewScratch[13] = 0f
        rotViewScratch[14] = 0f
        rotViewScratch[15] = 1f
        lastViewMatrixTranslationStripped = true

        backend.setDepthTest(false)
        backend.setDepthMask(false)
        backend.setBlending(false)
        shader.bind()
        shader.setUniform3f("uSunDir", state.sunDirX, state.sunDirY, state.sunDirZ)
        shader.setUniform3f("uZenithColor", state.zenithR, state.zenithG, state.zenithB)
        shader.setUniform3f("uHorizonColor", state.horizonR, state.horizonG, state.horizonB)
        shader.setUniform1f("uCloudTime", cloudTimeSeconds)
        shader.setUniform1f("uFovRad", (fovDeg * (PI / 180.0)).toFloat())
        shader.setUniform1f("uYawRad", (cameraYawDeg * (PI / 180.0)).toFloat())
        shader.setUniform1f("uPitchRad", (cameraPitchDeg * (PI / 180.0)).toFloat())
        shader.setUniformMatrix4fv("uRotOnlyView", rotViewScratch)
        backend.bindVertexArray(skyVao)
        backend.drawArrays(GlConstants.GL_TRIANGLES, 0, 3)
        backend.bindVertexArray(0)
        shader.unbind()
        backend.setDepthMask(true)
        backend.setDepthTest(true)
        skyboxRenderCount++
    }

    fun invalidate() {
        skyShader?.invalidate()
        skyVao = 0
        skyVbo = 0
    }

    fun release() {
        skyShader?.release()
        skyShader = null
        if (skyVbo != 0) {
            backend.deleteBuffer(skyVbo)
            skyVbo = 0
        }
        if (skyVao != 0) {
            backend.deleteVertexArray(skyVao)
            skyVao = 0
        }
    }

    companion object {
        /**
         * Detects `GL_EXT_clip_cull_distance` (GLES 3.2/desktop extension) via [GraphicsBackend.queryExtensions].
         */
        fun detectClipDistanceSupport(backend: GraphicsBackend): Boolean {
            val exts = backend.queryExtensions() ?: return false
            return exts.contains("GL_EXT_clip_cull_distance", ignoreCase = true) ||
                exts.contains("GL_APPLE_clip_distance", ignoreCase = true)
        }

        fun computeState(
            timeOfDayNormalized: Float,
            fogEnabled: Boolean,
            renderDistanceChunks: Int,
            distantViewEnabled: Boolean,
            distantViewDistanceChunks: Int,
            effectiveHorizonChunks: Int = renderDistanceChunks
        ): SkyFogState {
            val t = ((timeOfDayNormalized % 1f) + 1f) % 1f
            val angle = t * (2.0 * PI)
            val sunX = cos(angle).toFloat()
            val sunY = sin(angle).toFloat()
            val sunZ = 0.25f
            val dayFactor = ((sunY + 0.15f) / 0.65f).coerceIn(0f, 1f)
            val sunsetFactor = (1f - kotlin.math.abs(sunY) * 3.5f).coerceIn(0f, 1f)

            val zenithR = lerp(0.04f, 0.28f, dayFactor) + sunsetFactor * 0.12f
            val zenithG = lerp(0.06f, 0.52f, dayFactor) + sunsetFactor * 0.04f
            val zenithB = lerp(0.14f, 0.92f, dayFactor) - sunsetFactor * 0.10f

            val horizonR = lerp(0.08f, 0.68f, dayFactor) + sunsetFactor * 0.30f
            val horizonG = lerp(0.10f, 0.80f, dayFactor) + sunsetFactor * 0.12f
            val horizonB = lerp(0.18f, 0.98f, dayFactor) - sunsetFactor * 0.22f

            val clampedHorizonChunks = if (distantViewEnabled) {
                effectiveHorizonChunks.coerceIn(renderDistanceChunks.coerceAtLeast(1), max(renderDistanceChunks, distantViewDistanceChunks))
            } else {
                renderDistanceChunks.coerceAtLeast(1)
            }
            val activeEndBlocks = clampedHorizonChunks * 16f
            val fogStart = (activeEndBlocks * 0.62f).coerceAtLeast(16f)
            val fogEnd = activeEndBlocks.coerceAtLeast(fogStart + 16f)
            val rdBlocks = renderDistanceChunks.coerceAtLeast(1) * 16f
            return SkyFogState(
                sunDirX = sunX,
                sunDirY = sunY,
                sunDirZ = sunZ,
                zenithR = zenithR.coerceIn(0f, 1f),
                zenithG = zenithG.coerceIn(0f, 1f),
                zenithB = zenithB.coerceIn(0f, 1f),
                horizonR = horizonR.coerceIn(0f, 1f),
                horizonG = horizonG.coerceIn(0f, 1f),
                horizonB = horizonB.coerceIn(0f, 1f),
                fogStartBlocks = fogStart,
                fogEndBlocks = fogEnd,
                seamFadeStartBlocks = max(8f, rdBlocks - 16f),
                seamFadeEndBlocks = max(16f, rdBlocks),
                fogEnabled = fogEnabled
            )
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        /**
         * Builds the LOD vertex shader using hardware `gl_ClipDistance[0]` when supported
         * (zero fragment cost), otherwise passing `vRadialDist` for shader-side discard fallback.
         */
        fun buildLodVertexShader(useHardwareClipDistance: Boolean): String {
            val extHeader = if (useHardwareClipDistance) {
                "#extension GL_EXT_clip_cull_distance : require\n"
            } else {
                ""
            }
            val distOutput = if (useHardwareClipDistance) {
                "gl_ClipDistance[0] = vRadialDist - uClipRadius;"
            } else {
                "// Fallback: fragment shader discards vRadialDist < uClipRadius"
            }
            return """
                #version 300 es
                ${extHeader}layout(location = 0) in vec3 aPosition;
                layout(location = 1) in vec3 aColor;
                layout(location = 2) in vec3 aNormal;

                uniform mat4 uMVPMatrix;
                uniform vec3 uCameraOffset;
                uniform float uClipRadius;

                out vec3 vColor;
                out vec3 vNormal;
                out float vRadialDist;

                void main() {
                    vec3 relPos = aPosition + uCameraOffset;
                    vRadialDist = length(relPos.xz);
                    vColor = aColor;
                    vNormal = aNormal;
                    $distOutput
                    gl_Position = uMVPMatrix * vec4(relPos, 1.0);
                }
            """.trimIndent()
        }

        /**
         * Builds the LOD fragment shader with horizon fog blend, Bayer 4×4 dithered seam fade,
         * and fragment-discard fallback when `gl_ClipDistance` is unavailable.
         */
        fun buildLodFragmentShader(useHardwareClipDistance: Boolean): String {
            val clipFallback = if (!useHardwareClipDistance) {
                "if (vRadialDist < uClipRadius) { discard; }"
            } else {
                ""
            }
            return """
                #version 300 es
                precision highp float;

                in vec3 vColor;
                in vec3 vNormal;
                in float vRadialDist;

                uniform float uClipRadius;
                uniform vec3 uSunDir;
                uniform vec3 uFogColor;
                uniform float uFogStart;
                uniform float uFogEnd;
                uniform int uFogEnabled;
                uniform int uFadeEnabled;
                uniform float uFadeStart;
                uniform float uFadeEnd;

                out vec4 fragColor;

                float bayer4x4(ivec2 p) {
                    int x = p.x & 3;
                    int y = p.y & 3;
                    int idx = (y << 2) | x;
                    float m[16] = float[16](
                        0.0,  8.0,  2.0, 10.0,
                       12.0,  4.0, 14.0,  6.0,
                        3.0, 11.0,  1.0,  9.0,
                       15.0,  7.0, 13.0,  5.0
                    );
                    return (m[idx] + 0.5) / 16.0;
                }

                void main() {
                    $clipFallback
                    if (uFadeEnabled != 0) {
                        float fade = clamp((vRadialDist - uFadeStart) / max(1.0, uFadeEnd - uFadeStart), 0.0, 1.0);
                        if (fade < bayer4x4(ivec2(gl_FragCoord.xy))) {
                            discard;
                        }
                    }
                    float diff = max(dot(normalize(vNormal), normalize(uSunDir)), 0.0) * 0.45 + 0.55;
                    vec3 lit = vColor * diff;
                    if (uFogEnabled != 0) {
                        float f = clamp((vRadialDist - uFogStart) / max(1.0, uFogEnd - uFogStart), 0.0, 1.0);
                        lit = mix(lit, uFogColor, f);
                    }
                    fragColor = vec4(lit, 1.0);
                }
            """.trimIndent()
        }

        val SKYBOX_VERTEX_SHADER: String = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            out vec2 vUv;
            void main() {
                vUv = aPos * 0.5 + 0.5;
                gl_Position = vec4(aPos, 0.9999, 1.0);
            }
        """.trimIndent()

        val SKYBOX_FRAGMENT_SHADER: String = """
            #version 300 es
            precision mediump float;
            in vec2 vUv;
            uniform vec3 uSunDir;
            uniform vec3 uZenithColor;
            uniform vec3 uHorizonColor;
            uniform float uCloudTime;
            uniform float uFovRad;
            uniform float uYawRad;
            uniform float uPitchRad;
            uniform mat4 uRotOnlyView;
            out vec4 fragColor;

            void main() {
                vec2 ndc = vUv * 2.0 - 1.0;
                float halfTan = tan(max(0.1, uFovRad) * 0.5);
                // Construct view-space ray and transform by transpose of rotation-only view matrix (exact inverse, zero translation)
                vec3 viewRay = normalize(vec3(ndc.x * halfTan, ndc.y * halfTan, -1.0));
                mat3 rotT = transpose(mat3(uRotOnlyView));
                vec3 worldDir = normalize(rotT * viewRay);
                float elev = clamp(worldDir.y * 0.5 + 0.5, 0.0, 1.0);
                vec3 col = mix(uHorizonColor, uZenithColor, pow(clamp(worldDir.y, 0.0, 1.0), 0.65));

                // Procedural sun disc locked in world direction at infinity
                float sunAmt = max(dot(worldDir, normalize(uSunDir)), 0.0);
                col += vec3(1.0, 0.92, 0.72) * smoothstep(0.994, 0.999, sunAmt);

                // Subtle horizon glow band (real clouds render in world space via CloudSystem)
                float horizonGlow = (1.0 - smoothstep(0.0, 0.18, abs(worldDir.y))) * 0.12;
                col = mix(col, uHorizonColor, horizonGlow * (1.0 - elev * 0.5));
                fragColor = vec4(col, 1.0);
            }
        """.trimIndent()
    }
}
