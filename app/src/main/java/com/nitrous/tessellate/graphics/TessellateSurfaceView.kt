package com.nitrous.tessellate.graphics

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import com.nitrous.tessellate.core.TessellateEngine
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay

/**
 * Custom GLSurfaceView configured for OpenGL ES 3.2 runtime with emulator-safe fallbacks.
 * Probes `EGL_KHR_create_context` before requesting GLES 3.2 minor version, prioritizes
 * `EGL_OPENGL_ES3_BIT_KHR` then `EGL_OPENGL_ES2_BIT` (needed on SwiftShader/Goldfish emulators
 * that expose GLES 3.0 via ES2 bit), and safely falls back to GLES 3.0 / 2.0 contexts.
 */
class TessellateSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    autoInitializeEngine: Boolean = true
) : GLSurfaceView(context, attrs) {

    val engine = TessellateEngine(context, autoInitialize = autoInitializeEngine)

    init {
        // Default client version hint (custom factory/chooser handles 3.2 -> 3.0 -> 2.0 probing)
        setEGLContextClientVersion(3)

        // Custom resilient EGLContextFactory requesting OpenGL ES 3.2 with safe fallback to 3.0 / 2.0
        setEGLContextFactory(object : EGLContextFactory {
            override fun createContext(egl: EGL10, display: EGLDisplay, config: EGLConfig): EGLContext {
                // Clear any lingering EGL errors from prior attempts or driver initialization
                clearEglErrors(egl)

                var context: EGLContext? = null
                if (supportsKhrCreateContext(egl, display)) {
                    try {
                        val gles32Attribs = buildGles32ContextAttribs()
                        context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, gles32Attribs)
                    } catch (t: Throwable) {
                        Log.w(TAG, "GLES 3.2 context attempt threw, falling back to GLES 3.0", t)
                        context = null
                    }
                } else {
                    Log.i(TAG, "EGL_KHR_create_context unavailable on device/emulator; requesting standard GLES 3.0 context")
                }

                if (context == null || context == EGL10.EGL_NO_CONTEXT) {
                    clearEglErrors(egl)
                    val gles30Attribs = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL10.EGL_NONE)
                    context = try {
                        egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, gles30Attribs)
                    } catch (t: Throwable) {
                        Log.w(TAG, "GLES 3.0 context attempt threw, falling back to GLES 2.0", t)
                        null
                    }
                }

                if (context == null || context == EGL10.EGL_NO_CONTEXT) {
                    clearEglErrors(egl)
                    Log.w(TAG, "GLES 3.0 context creation failed, attempting fallback to GLES 2.0")
                    val fallbackAttrib = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE)
                    context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, fallbackAttrib)
                }

                if (context == null || context == EGL10.EGL_NO_CONTEXT) {
                    engine.notifyUnsupportedGles("Detected: Failed to create any OpenGL ES context (EGL_NO_CONTEXT)")
                }

                return context ?: EGL10.EGL_NO_CONTEXT
            }

            override fun destroyContext(egl: EGL10, display: EGLDisplay, context: EGLContext) {
                if (!egl.eglDestroyContext(display, context)) {
                    Log.e(TAG, "Failed to destroy EGLContext: " + egl.eglGetError())
                }
            }
        })

        // Resilient ConfigChooser: ES3_BIT_KHR -> ES2_BIT (RGBA8888 / RGB565 / generic) -> Window fallback
        setEGLConfigChooser(object : EGLConfigChooser {
            override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
                val numConfigs = IntArray(1)
                val specs = buildCandidateConfigSpecs()
                var matchedSpec: IntArray? = null
                for (spec in specs) {
                    clearEglErrors(egl)
                    if (egl.eglChooseConfig(display, spec, null, 0, numConfigs) && numConfigs[0] > 0) {
                        matchedSpec = spec
                        break
                    }
                }

                val chosenSpec = matchedSpec ?: run {
                    engine.notifyUnsupportedGles("Detected: No compatible EGL configs found on device")
                    throw IllegalStateException("No compatible EGL configs found on device")
                }

                val configs = arrayOfNulls<EGLConfig>(numConfigs[0])
                egl.eglChooseConfig(display, chosenSpec, configs, numConfigs[0], numConfigs)

                val validConfigs = configs.filterNotNull()
                if (validConfigs.isEmpty()) {
                    engine.notifyUnsupportedGles("Detected: Failed to pick valid EGL config")
                    throw IllegalStateException("Failed to pick valid EGL config")
                }

                val attribVal = IntArray(1)
                fun readAttrib(cfg: EGLConfig, attrib: Int): Int {
                    return if (egl.eglGetConfigAttrib(display, cfg, attrib, attribVal)) attribVal[0] else 0
                }

                return validConfigs.maxBy { cfg ->
                    scoreEglConfig(
                        surfaceType = readAttrib(cfg, EGL_SURFACE_TYPE),
                        renderableType = readAttrib(cfg, EGL10.EGL_RENDERABLE_TYPE),
                        depthSize = readAttrib(cfg, EGL10.EGL_DEPTH_SIZE),
                        redSize = readAttrib(cfg, EGL10.EGL_RED_SIZE),
                        alphaSize = readAttrib(cfg, EGL10.EGL_ALPHA_SIZE),
                        caveat = readAttrib(cfg, EGL10.EGL_CONFIG_CAVEAT)
                    )
                }
            }
        })

        preserveEGLContextOnPause = true
        setRenderer(engine)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!engine.isStartupInitialized || engine.isEngineDestroyed) {
            return super.onTouchEvent(event)
        }
        return engine.onTouchEvent(event) || super.onTouchEvent(event)
    }

    fun handlePause() {
        engine.onPause()
        onPause()
    }

    fun handleResume() {
        onResume()
        engine.onResume()
    }

    fun handleDestroy() {
        engine.touchController.resetAllInputs()
        queueEvent {
            engine.onDestroy()
        }
        engine.releaseNonGlResourcesOnShutdown()
    }

    companion object {
        private const val TAG = "Tessellate.SurfaceView"
        const val EGL_CONTEXT_CLIENT_VERSION = 0x3098
        const val EGL_CONTEXT_MINOR_VERSION_KHR = 0x30FB
        const val EGL_OPENGL_ES2_BIT = 0x0004
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        const val EGL_SURFACE_TYPE = 0x3033
        const val EGL_WINDOW_BIT = 0x0004

        fun clearEglErrors(egl: EGL10) {
            var remaining = 8
            while (remaining-- > 0 && egl.eglGetError() != EGL10.EGL_SUCCESS) {
                // Drain prior EGL error state cleanly
            }
        }

        fun supportsKhrCreateContext(egl: EGL10, display: EGLDisplay): Boolean {
            val extensions = try {
                egl.eglQueryString(display, EGL10.EGL_EXTENSIONS)
            } catch (_: Throwable) {
                null
            } ?: return false
            return extensions.split(' ', '\t', '\n', '\r').any { it == "EGL_KHR_create_context" }
        }

        fun buildGles32ContextAttribs(): IntArray = intArrayOf(
            EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL_CONTEXT_MINOR_VERSION_KHR, 2,
            EGL10.EGL_NONE
        )

        fun buildGles3ConfigSpec(): IntArray = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_DEPTH_SIZE, 16,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL10.EGL_NONE
        )

        fun buildCandidateConfigSpecs(): List<IntArray> = listOf(
            // 1. Hardware ES3 RGBA8888 + Depth >= 16
            buildGles3ConfigSpec(),
            // 2. Emulator / SwiftShader ES3-via-ES2-bit RGBA8888 + Depth >= 16
            intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_NONE
            ),
            // 3. 16-bit virtual display fallback (RGB565 + Depth >= 16 + ES2 bit)
            intArrayOf(
                EGL10.EGL_RED_SIZE, 5,
                EGL10.EGL_GREEN_SIZE, 6,
                EGL10.EGL_BLUE_SIZE, 5,
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_NONE
            ),
            // 4. Minimal ES2/ES3 window surface with depth buffer
            intArrayOf(
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_NONE
            ),
            // 5. Minimal ES2/ES3 window surface (any depth)
            intArrayOf(
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_NONE
            ),
            // 6. Unfiltered window config (scorer prefers ES3/ES2 + depth)
            intArrayOf(
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL10.EGL_NONE
            )
        )

        fun scoreEglConfig(
            surfaceType: Int,
            renderableType: Int,
            depthSize: Int,
            redSize: Int,
            alphaSize: Int,
            caveat: Int
        ): Int {
            var score = 0
            if ((surfaceType and EGL_WINDOW_BIT) != 0) score += 1000
            if ((renderableType and EGL_OPENGL_ES3_BIT_KHR) != 0) score += 500
            if ((renderableType and EGL_OPENGL_ES2_BIT) != 0) score += 300
            if (depthSize >= 16) score += 100 else if (depthSize > 0) score += 40
            if (redSize >= 8) score += 40
            if (alphaSize >= 8) score += 20
            if (caveat == EGL10.EGL_SLOW_CONFIG) score -= 10
            return score
        }
    }
}
