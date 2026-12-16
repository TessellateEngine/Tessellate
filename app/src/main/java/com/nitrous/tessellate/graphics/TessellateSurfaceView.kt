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
 * Custom GLSurfaceView configured for OpenGL ES 3.2 runtime.
 * Requests a GLES 3.2 context (`major=3, minor=2`) and ES3 renderable config, with fallback-tolerant
 * EGL selection to prevent "No config chosen" or emulator-specific EGL initialization crashes.
 */
class TessellateSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    autoInitializeEngine: Boolean = true
) : GLSurfaceView(context, attrs) {

    val engine = TessellateEngine(context, autoInitialize = autoInitializeEngine)

    init {
        // Set EGL context client version to 3 (OpenGL ES 3.x)
        setEGLContextClientVersion(3)

        // Custom resilient EGLContextFactory requesting OpenGL ES 3.2 with safe fallback to 3.0 / 2.0
        setEGLContextFactory(object : EGLContextFactory {
            override fun createContext(egl: EGL10, display: EGLDisplay, config: EGLConfig): EGLContext {
                // Clear any lingering EGL errors from prior attempts or driver initialization
                while (egl.eglGetError() != EGL10.EGL_SUCCESS) {}

                val gles32Attribs = buildGles32ContextAttribs()
                var context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, gles32Attribs)
                if (context == null || context == EGL10.EGL_NO_CONTEXT) {
                    while (egl.eglGetError() != EGL10.EGL_SUCCESS) {}
                    Log.w(TAG, "GLES 3.2 context creation failed, falling back to GLES 3.0")
                    val gles30Attribs = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL10.EGL_NONE)
                    context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, gles30Attribs)
                }
                if (context == null || context == EGL10.EGL_NO_CONTEXT) {
                    while (egl.eglGetError() != EGL10.EGL_SUCCESS) {}
                    Log.w(TAG, "GLES 3.0 context creation failed, attempting fallback to GLES 2.0")
                    val fallbackAttrib = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE)
                    context = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, fallbackAttrib)
                }
                return context
            }

            override fun destroyContext(egl: EGL10, display: EGLDisplay, context: EGLContext) {
                if (!egl.eglDestroyContext(display, context)) {
                    Log.e(TAG, "Failed to destroy EGLContext: " + egl.eglGetError())
                }
            }
        })

        // Resilient ConfigChooser: ES3 RGBA8888 with Depth >= 16 and verified EGL_WINDOW_BIT
        setEGLConfigChooser(object : EGLConfigChooser {
            override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
                val primarySpec = buildGles3ConfigSpec()
                val rgbaDepthSpec = intArrayOf(
                    EGL10.EGL_RED_SIZE, 8,
                    EGL10.EGL_GREEN_SIZE, 8,
                    EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_ALPHA_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, 16,
                    EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                    EGL10.EGL_NONE
                )
                val fallbackSpec = intArrayOf(
                    EGL10.EGL_DEPTH_SIZE, 16,
                    EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                    EGL10.EGL_NONE
                )
                val numConfigs = IntArray(1)
                var chosenSpec = primarySpec
                if (!egl.eglChooseConfig(display, primarySpec, null, 0, numConfigs) || numConfigs[0] <= 0) {
                    chosenSpec = rgbaDepthSpec
                    if (!egl.eglChooseConfig(display, rgbaDepthSpec, null, 0, numConfigs) || numConfigs[0] <= 0) {
                        chosenSpec = fallbackSpec
                        if (!egl.eglChooseConfig(display, fallbackSpec, null, 0, numConfigs) || numConfigs[0] <= 0) {
                            throw IllegalStateException("No compatible EGL configs found on device")
                        }
                    }
                }

                val configs = arrayOfNulls<EGLConfig>(numConfigs[0])
                egl.eglChooseConfig(display, chosenSpec, configs, numConfigs[0], numConfigs)

                // Select the first non-null config that explicitly supports EGL_WINDOW_BIT
                val attribVal = IntArray(1)
                val windowConfig = configs.filterNotNull().firstOrNull { cfg ->
                    if (egl.eglGetConfigAttrib(display, cfg, EGL_SURFACE_TYPE, attribVal)) {
                        (attribVal[0] and EGL_WINDOW_BIT) != 0
                    } else false
                } ?: configs.filterNotNull().firstOrNull() ?: throw IllegalStateException("Failed to pick valid EGL config")

                return windowConfig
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
    }

    companion object {
        private const val TAG = "Tessellate.SurfaceView"
        const val EGL_CONTEXT_CLIENT_VERSION = 0x3098
        const val EGL_CONTEXT_MINOR_VERSION_KHR = 0x30FB
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        const val EGL_SURFACE_TYPE = 0x3033
        const val EGL_WINDOW_BIT = 0x0004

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
    }
}
