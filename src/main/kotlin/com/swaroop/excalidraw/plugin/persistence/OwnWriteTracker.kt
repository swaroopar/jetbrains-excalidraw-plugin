package com.swaroop.excalidraw.plugin.persistence

import com.intellij.openapi.vfs.VirtualFile

/**
 * [ScenePersistence] decorator that records when the editor itself is writing the file.
 *
 * VFS fires the content-change event for a write synchronously, inside the write call,
 * so a change event seen while [isWriting] is false came from outside the editor (git,
 * another tool) and must reload the canvas instead of being overwritten by the next
 * autosave (specs/tla/ExternalChange.tla).
 */
class OwnWriteTracker(private val delegate: ScenePersistence) : ScenePersistence by delegate {

    @Volatile
    var isWriting: Boolean = false
        private set

    override fun writeScene(file: VirtualFile, scene: Scene) = tracked { delegate.writeScene(file, scene) }

    override fun writePngScene(file: VirtualFile, base64Png: String) =
        tracked { delegate.writePngScene(file, base64Png) }

    private fun tracked(write: () -> Unit) {
        isWriting = true
        try {
            write()
        } finally {
            isWriting = false
        }
    }
}
