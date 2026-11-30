package com.swaroop.excalidraw.plugin.persistence.document

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vfs.VirtualFile
import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.persistence.PngSceneEmbedder
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.settings.ExcalidrawExtensionSettings

/**
 * [SceneDocument] adapter for scene-embedded `.excalidraw.png` files.
 *
 * Both load and save round-trip through the bridge asynchronously: load extracts
 * the embedded scene JSON from the PNG bytes via the JS side, and save re-embeds
 * the current scene into a freshly rendered PNG. One instance is created per open
 * editor, so [extracted] tracks whether *this* file's extraction round-trip has
 * settled the canvas — [save] refuses to run until it has, since writing before
 * that point would overwrite the file with canvas state unrelated to it.
 *
 * Only one re-export is in flight at a time. A save requested meanwhile waits; a newer
 * one replaces it (the replaced save reports [SceneSaveResult.Skipped]). So the file
 * always ends at the newest scene and never goes back to an older one
 * (specs/tla/PngAutosave.tla).
 */
class PngSceneDocument(
    private val persistenceService: ScenePersistence,
    // Read on every save so a settings change applies without reopening the file.
    private val pngScale: () -> Int = {
        ExcalidrawExtensionSettings.getInstance()?.getPngExportScale()
            ?: ExcalidrawExtensionSettings.DEFAULT_PNG_SCALE
    }
) : SceneDocument {

    @Volatile
    private var extracted: Boolean = false

    private class PendingSave(
        val file: VirtualFile,
        val scene: Scene,
        val bridge: ExcalidrawJsBridge,
        val onResult: (SceneSaveResult) -> Unit
    )

    private val saveLock = Any()

    /** A re-export is in flight (requested, result not yet handled). Guarded by [saveLock]. */
    private var saving: Boolean = false

    /** Newest save waiting for the in-flight one. Guarded by [saveLock]. */
    private var queued: PendingSave? = null

    /**
     * Bumped by every [load]. A save started before a reload renders the old canvas, so
     * its result must not overwrite the reloaded file (specs/tla/ExternalChange.tla).
     */
    @Volatile
    private var loadGeneration: Int = 0

    override fun load(file: VirtualFile, bridge: ExcalidrawJsBridge, onResult: (SceneLoadResult) -> Unit) {
        loadGeneration++
        val superseded = synchronized(saveLock) { queued.also { queued = null } }
        superseded?.onResult?.invoke(SceneSaveResult.Skipped)
        val application = ApplicationManager.getApplication()
        val bytes: ByteArray = if (application != null) {
            ReadAction.nonBlocking<ByteArray> { file.contentsToByteArray() }.executeSynchronously()
        } else {
            file.contentsToByteArray()
        }
        val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val dataUrl = "data:image/png;base64,$base64"

        bridge.installReturnChannel()
        bridge.installClipboardBridge()

        bridge.registerPngExtractedCallback { msg ->
            val deliver: () -> Unit = {
                if (msg.error != null) {
                    LOG.info(
                        "PngSceneDocument: '${file.path}' has no embedded scene " +
                            "(${msg.error}) — opening as a new blank drawing"
                    )
                    extracted = true
                    onResult(SceneLoadResult.LoadedAndBaselined(Scene.empty()))
                } else {
                    extracted = true
                    val scene = msg.sceneJson?.let { Scene.fromLenientJson(it) } ?: Scene.empty()
                    onResult(SceneLoadResult.LoadedAndBaselined(scene))
                }
            }
            if (application != null) {
                application.invokeLater(deliver)
            } else {
                deliver()
            }
        }

        bridge.requestPngExtract(dataUrl)
    }

    override fun save(
        file: VirtualFile,
        scene: Scene,
        bridge: ExcalidrawJsBridge,
        onResult: (SceneSaveResult) -> Unit
    ) {
        if (!extracted) {
            onResult(SceneSaveResult.Skipped)
            return
        }
        val request = PendingSave(file, scene, bridge, onResult)
        var superseded: PendingSave? = null
        val startNow = synchronized(saveLock) {
            if (saving) {
                superseded = queued
                queued = request
                false
            } else {
                saving = true
                true
            }
        }
        superseded?.onResult?.invoke(SceneSaveResult.Skipped)
        if (startNow) startExport(request)
    }

    /**
     * Writes [scene] into the existing PNG in Kotlin ([PngSceneEmbedder]): the scene that
     * re-opens is up to date; the image keeps its old pixels until the next normal save.
     * Skipped before extraction (same gate as [save]); Failed if the file is not a PNG.
     */
    override fun saveWithoutBrowser(file: VirtualFile, scene: Scene): SceneSaveResult {
        if (!extracted) return SceneSaveResult.Skipped
        return try {
            val png = PngSceneEmbedder.embed(file.contentsToByteArray(), scene.toCanonicalJson())
            persistenceService.writePngScene(file, java.util.Base64.getEncoder().encodeToString(png))
            SceneSaveResult.Saved
        } catch (e: IllegalArgumentException) {
            LOG.warn("PngSceneDocument: cannot embed the scene into '${file.path}' on close: ${e.message}")
            SceneSaveResult.Failed(e.message ?: "not a PNG")
        }
    }

    private fun startExport(request: PendingSave) {
        val generation = loadGeneration
        request.bridge.exportPngScene(request.scene.toCanonicalJson(), pngScale()) { msg ->
            // Delivered on the EDT by the bridge.
            if (generation != loadGeneration) {
                request.onResult(SceneSaveResult.Skipped)
            } else if (msg.error != null) {
                request.onResult(SceneSaveResult.Failed(msg.error))
            } else if (msg.base64Png != null) {
                persistenceService.writePngScene(request.file, msg.base64Png)
                request.onResult(SceneSaveResult.Saved)
            }
            // base64Png == null AND error == null: unexpected — no write, no crash.
            val next = synchronized(saveLock) {
                val n = queued
                queued = null
                if (n == null) saving = false
                n
            }
            next?.let { startExport(it) }
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(PngSceneDocument::class.java)
    }
}
