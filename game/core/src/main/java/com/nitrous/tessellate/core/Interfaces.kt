package com.nitrous.tessellate.core

import com.nitrous.tessellate.graphics.Camera
import com.nitrous.tessellate.graphics.GraphicsBackend

/**
 * High-level graphics runtime interface for Tessellate.
 * Encapsulates the graphics lifecycle and decouples game systems
 * from underlying graphics engine backends.
 */
interface IGraphicsRuntime {
    val backend: GraphicsBackend
    val texturePipeline: ITexturePipeline
    val camera: Camera

    fun onSurfaceCreated()
    fun onSurfaceChanged(width: Int, height: Int)
    fun onDrawFrame()
    fun onPause()
    fun onResume()
    fun onDestroy()
}

/**
 * Diagnostic result when querying or loading a texture.
 */
data class TextureDiagnostic(
    val textureId: String,
    val isSuccess: Boolean,
    val isFallback: Boolean,
    val message: String
)

/**
 * Texture pipeline interface managing asset loading, filtering,
 * UV mapping lookup, and diagnostic fallbacks.
 */
interface ITexturePipeline {
    fun loadTexture(id: String, assetPath: String): Boolean
    fun getTextureHandle(id: String): Int
    fun getDiagnostic(id: String): TextureDiagnostic
    fun getAllLoadedIds(): List<String>
    fun reloadAll()
    fun release()
}

/**
 * Scene interface representing renderable voxel environments.
 */
interface IGameScene {
    fun init(runtime: IGraphicsRuntime)
    fun update(deltaTimeSeconds: Float)
    fun render(runtime: IGraphicsRuntime)
    fun release()
}
