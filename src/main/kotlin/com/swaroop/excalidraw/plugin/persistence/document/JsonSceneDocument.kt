package com.swaroop.excalidraw.plugin.persistence.document

import com.intellij.openapi.vfs.VirtualFile
import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawParseException
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import com.swaroop.excalidraw.plugin.persistence.Scene

/**
 * [SceneDocument] adapter for plain `.excalidraw` JSON files.
 *
 * Load and save are both synchronous — no bridge round-trip is required to
 * reconcile the canvas against the file, so [SceneLoadResult.LoadedAwaitingEcho]
 * is always returned (the caller seeds its baseline from the canvas's own render
 * echo instead).
 */
class JsonSceneDocument(
    private val persistenceService: ScenePersistence
) : SceneDocument {

    override fun load(file: VirtualFile, bridge: ExcalidrawJsBridge, onResult: (SceneLoadResult) -> Unit) {
        try {
            val scene = persistenceService.readSceneOrNew(file)
            bridge.installReturnChannel()
            bridge.installClipboardBridge()
            // Arm only once the page confirms the scene is on the canvas: edits made
            // before that are replaced by the load and must not be autosaved over the
            // file (specs/tla/LoadRace.tla).
            bridge.loadScene(scene) { onResult(SceneLoadResult.LoadedAwaitingEcho) }
        } catch (ex: ExcalidrawParseException) {
            val message = ex.message ?: "Cannot parse Excalidraw file '${ex.filePath}'"
            onResult(SceneLoadResult.Failed(message))
        }
    }

    override fun save(
        file: VirtualFile,
        scene: Scene,
        bridge: ExcalidrawJsBridge,
        onResult: (SceneSaveResult) -> Unit
    ) {
        onResult(saveWithoutBrowser(file, scene))
    }

    /** Plain JSON never needs the browser to save. */
    override fun saveWithoutBrowser(file: VirtualFile, scene: Scene): SceneSaveResult {
        persistenceService.writeScene(file, scene)
        return SceneSaveResult.Saved
    }
}
