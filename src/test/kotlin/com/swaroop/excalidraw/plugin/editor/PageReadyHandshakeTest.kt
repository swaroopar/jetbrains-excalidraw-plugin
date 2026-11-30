package com.swaroop.excalidraw.plugin.editor

import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.jcef.ExcalidrawJcefHost
import com.swaroop.excalidraw.plugin.jcef.FakeCefBrowserHandle
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawPersistenceService
import com.swaroop.excalidraw.plugin.theme.ExcalidrawThemeController
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * JCEF's loadEnd only means "document loaded" — React mounts the Excalidraw app (and
 * defines the `window.__excalidraw*__` functions) asynchronously after that. Kotlin
 * must wait for the page's `ready` message before pushing the scene, PNG extraction
 * or theme (specs/tla/LoadRace.tla, PngAutosave.tla EventuallyExtracted, ThemeSync.tla).
 */
class PageReadyHandshakeTest {

    private val readyMessage = """{"type":"ready"}"""

    private class Opened(
        val editor: ExcalidrawFileEditor,
        val bridge: ExcalidrawJsBridge,
        val host: FakeCefBrowserHandle,
        val js: MutableList<String>
    )

    private fun open(name: String, content: ByteArray): Opened {
        val js = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js.add(it) })
        val host = FakeCefBrowserHandle()
        val editor = ExcalidrawFileEditor.createForTest(
            file = StubVirtualFile(name, content),
            jcefHost = ExcalidrawJcefHost.createForTest(host),
            bridge = bridge,
            persistenceService = ExcalidrawPersistenceService(),
            notifier = { }
        )
        return Opened(editor, bridge, host, js)
    }

    private val scene =
        """{"type":"excalidraw","version":2,"elements":[{"id":"orig","type":"rectangle"}],"appState":{}}"""
            .toByteArray()

    @Test
    fun `scene is not pushed at loadEnd but once the page reports ready`() {
        val o = open("a.excalidraw", scene)

        o.host.simulateLoadEnd()
        assertFalse(o.js.any { it.contains(ExcalidrawJsBridge.LOAD_SCENE_FN) },
            "loadEnd alone must not push the scene; React may not have mounted yet: ${o.js}")

        o.bridge.simulateSceneChange(readyMessage)
        assertEquals(1, o.js.count { it.contains(ExcalidrawJsBridge.LOAD_SCENE_FN) })
        assertTrue(o.js.last { it.contains(ExcalidrawJsBridge.LOAD_SCENE_FN) }.contains("orig"))
        o.editor.dispose()
    }

    @Test
    fun `loadEnd asks a page that is already ready to say so`() {
        val o = open("a.excalidraw", scene)

        o.host.simulateLoadEnd()

        assertTrue(o.js.any { it.contains("__excalidrawPageReady__") },
            "loadEnd must probe for a page that became ready before the return channel existed: ${o.js}")
        o.editor.dispose()
    }

    @Test
    fun `a repeated ready message does not load the scene twice`() {
        val o = open("a.excalidraw", scene)
        o.host.simulateLoadEnd()

        o.bridge.simulateSceneChange(readyMessage)
        o.bridge.simulateSceneChange(readyMessage)

        assertEquals(1, o.js.count { it.contains(ExcalidrawJsBridge.LOAD_SCENE_FN) })
        o.editor.dispose()
    }

    @Test
    fun `png extraction waits for the page to be ready`() {
        val o = open("a.excalidraw.png", ByteArray(8))

        o.host.simulateLoadEnd()
        assertFalse(o.js.any { it.contains(ExcalidrawJsBridge.LOAD_PNG_FN) },
            "loadEnd alone must not request PNG extraction: ${o.js}")

        o.bridge.simulateSceneChange(readyMessage)
        assertEquals(1, o.js.count { it.contains(ExcalidrawJsBridge.LOAD_PNG_FN) })
        o.editor.dispose()
    }

    @Test
    fun `initial theme push waits for the page to be ready`() {
        val js = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js.add(it) })
        val host = FakeCefBrowserHandle()
        val editor = ExcalidrawFileEditor.createForTest(
            file = StubVirtualFile("a.excalidraw", scene),
            jcefHost = ExcalidrawJcefHost.createForTest(host),
            bridge = bridge,
            persistenceService = ExcalidrawPersistenceService(),
            notifier = { },
            themeController = ExcalidrawThemeController(
                bridge = bridge,
                themeProvider = { "dark" },
                listenerRegistrar = { _ -> }
            )
        )

        host.simulateLoadEnd()
        assertFalse(js.any { it.contains(ExcalidrawJsBridge.THEME_FN) },
            "loadEnd alone must not push the theme (specs/tla/ThemeSync.tla): $js")

        bridge.simulatePageReady()
        assertTrue(js.any { it.contains(ExcalidrawJsBridge.THEME_FN) && it.contains("dark") })
        editor.dispose()
    }
}
