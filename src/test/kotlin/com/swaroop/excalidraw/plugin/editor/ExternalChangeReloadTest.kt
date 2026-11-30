package com.swaroop.excalidraw.plugin.editor

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.editor.autosave.ManualScheduler
import com.swaroop.excalidraw.plugin.jcef.ExcalidrawJcefHost
import com.swaroop.excalidraw.plugin.jcef.FakeCefBrowserHandle
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawPersistenceService
import com.swaroop.excalidraw.plugin.persistence.OwnWriteTracker
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A file changed outside the canvas (git checkout/pull, another tool) must be reloaded
 * into the canvas, and a pending autosave of the old canvas must not overwrite it
 * (specs/tla/ExternalChange.tla, ExternalKept).
 */
class ExternalChangeReloadTest {

    private class RecordingPersistence(
        private val real: ScenePersistence = ExcalidrawPersistenceService()
    ) : ScenePersistence {
        val written = mutableListOf<Scene>()
        override fun readScene(file: VirtualFile) = real.readScene(file)
        override fun readSceneOrNew(file: VirtualFile) = real.readSceneOrNew(file)
        override fun writeScene(file: VirtualFile, scene: Scene) { written.add(scene) }
        override fun writePngScene(file: VirtualFile, base64Png: String) = Unit
    }

    private fun sceneJson(vararg ids: String) =
        """{"type":"excalidraw","version":2,"elements":[${ids.joinToString(",") { """{"id":"$it","type":"rectangle"}""" }}],"appState":{}}"""

    private fun change(vararg ids: String) =
        """{"type":"sceneChange","elements":[${ids.joinToString(",") { """{"id":"$it","type":"rectangle"}""" }}],"appState":{}}"""

    @Test
    fun `an external change replaces the canvas and cancels the pending autosave`() {
        val js = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js.add(it) })
        val host = FakeCefBrowserHandle()
        val file = StubVirtualFile("a.excalidraw", sceneJson("orig").toByteArray())
        val persistence = RecordingPersistence()
        val scheduler = ManualScheduler()
        val editor = ExcalidrawFileEditor.createForTest(
            file = file,
            jcefHost = ExcalidrawJcefHost.createForTest(host),
            bridge = bridge,
            persistenceService = persistence,
            notifier = { },
            scheduler = scheduler
        )
        host.simulateLoadEnd()
        bridge.simulatePageReady()
        bridge.simulateSceneLoaded()
        bridge.simulateSceneChange(change("orig"))          // echo -> baseline
        bridge.simulateSceneChange(change("orig", "user"))  // edit -> autosave pending

        file.replaceContent(sceneJson("orig", "ext").toByteArray())   // e.g. git pull
        editor.onExternalFileChange()

        scheduler.flush()
        assertTrue(persistence.written.isEmpty(), "the stale canvas must not be written over the external change")
        assertTrue(js.last { it.contains(ExcalidrawJsBridge.LOAD_SCENE_FN) }.contains("ext"),
            "the canvas must be reloaded with the new file content")
        assertFalse(editor.isModified, "after a reload the canvas matches the file")

        // The reload settles like a normal open; then new edits save on top of the external change.
        bridge.simulateSceneLoaded()
        bridge.simulateSceneChange(change("orig", "ext"))
        bridge.simulateSceneChange(change("orig", "ext", "user2"))
        scheduler.flush()
        assertEquals(1, persistence.written.size)
        val saved = persistence.written.single().toCanonicalJson()
        assertTrue(saved.contains("ext") && saved.contains("user2"), saved)
        editor.dispose()
    }

    @Test
    fun `an external change before the page loaded is ignored`() {
        val js = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js.add(it) })
        val host = FakeCefBrowserHandle()
        val editor = ExcalidrawFileEditor.createForTest(
            file = StubVirtualFile("a.excalidraw", sceneJson("orig").toByteArray()),
            jcefHost = ExcalidrawJcefHost.createForTest(host),
            bridge = bridge,
            persistenceService = RecordingPersistence(),
            notifier = { }
        )

        editor.onExternalFileChange()

        assertTrue(js.none { it.contains(ExcalidrawJsBridge.LOAD_SCENE_FN) },
            "the first load will read the new content anyway")
        editor.dispose()
    }

    @Test
    fun `only content changes of this file made while the editor is not writing count as external`() {
        val file = StubVirtualFile("a.excalidraw", ByteArray(0))
        val other = StubVirtualFile("b.excalidraw", ByteArray(0))

        fun event(f: VirtualFile) = VFileContentChangeEvent(null, f, 0L, 1L)

        assertTrue(ExcalidrawFileEditor.isExternalChange(listOf(event(file)), file, ownWriteInProgress = false))
        assertFalse(ExcalidrawFileEditor.isExternalChange(listOf(event(file)), file, ownWriteInProgress = true),
            "the editor's own save fires its VFS event while it is writing")
        assertFalse(ExcalidrawFileEditor.isExternalChange(listOf(event(other)), file, ownWriteInProgress = false))
    }

    @Test
    fun `OwnWriteTracker marks the duration of every write`() {
        var seenDuringScene = false
        var seenDuringPng = false
        lateinit var tracker: OwnWriteTracker
        tracker = OwnWriteTracker(object : ScenePersistence {
            override fun readScene(file: VirtualFile) = Scene.empty()
            override fun readSceneOrNew(file: VirtualFile) = Scene.empty()
            override fun writeScene(file: VirtualFile, scene: Scene) { seenDuringScene = tracker.isWriting }
            override fun writePngScene(file: VirtualFile, base64Png: String) { seenDuringPng = tracker.isWriting }
        })
        val file = StubVirtualFile("a.excalidraw", ByteArray(0))

        tracker.writeScene(file, Scene.empty())
        tracker.writePngScene(file, "AA==")

        assertTrue(seenDuringScene && seenDuringPng)
        assertFalse(tracker.isWriting)
    }
}
