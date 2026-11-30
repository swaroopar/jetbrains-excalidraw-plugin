package com.swaroop.excalidraw.plugin.editor

import com.intellij.openapi.vfs.VirtualFile
import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.editor.autosave.ManualScheduler
import com.swaroop.excalidraw.plugin.jcef.ExcalidrawJcefHost
import com.swaroop.excalidraw.plugin.jcef.FakeCefBrowserHandle
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawPersistenceService
import com.swaroop.excalidraw.plugin.persistence.PngSceneEmbedder
import com.swaroop.excalidraw.plugin.persistence.PngSceneEmbedderTest
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Closing a .excalidraw.png editor right after an edit writes the edit into the PNG
 * without the browser, which the IDE disposes before the editor (specs/tla/CloseFlush.tla).
 */
class PngCloseFlushTest {

    private class RecordingPersistence(
        private val real: ScenePersistence = ExcalidrawPersistenceService()
    ) : ScenePersistence {
        val pngWrites = mutableListOf<ByteArray>()
        override fun readScene(file: VirtualFile) = real.readScene(file)
        override fun readSceneOrNew(file: VirtualFile) = real.readSceneOrNew(file)
        override fun writeScene(file: VirtualFile, scene: Scene) = Unit
        override fun writePngScene(file: VirtualFile, base64Png: String) {
            pngWrites.add(Base64.getDecoder().decode(base64Png))
        }
    }

    @Test
    fun `closing right after an edit embeds the edit even though the browser is gone`() {
        val bridge = ExcalidrawJsBridge.createForTest(injector = { })
        val host = FakeCefBrowserHandle()
        val persistence = RecordingPersistence()
        val editor = ExcalidrawFileEditor.createForTest(
            file = StubVirtualFile("a.excalidraw.png", PngSceneEmbedderTest.BASE_PNG),
            jcefHost = ExcalidrawJcefHost.createForTest(host),
            bridge = bridge,
            persistenceService = persistence,
            notifier = { },
            scheduler = ManualScheduler()
        )
        host.simulateLoadEnd()
        bridge.simulatePageReady()
        bridge.simulatePngExtracted("""{"type":"pngExtracted","error":"No Excalidraw scene found"}""")
        bridge.simulateSceneChange(
            """{"type":"sceneChange","elements":[{"id":"late-edit","type":"rectangle"}],"appState":{}}"""
        )

        bridge.dispose()   // the IDE disposes children (browser, bridge) before the editor
        editor.dispose()

        assertEquals(1, persistence.pngWrites.size)
        assertTrue(PngSceneEmbedder.extract(persistence.pngWrites.single())!!.contains("late-edit"))
    }
}
