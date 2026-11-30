package com.swaroop.excalidraw.plugin.persistence.document

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.vfs.VirtualFile
import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.editor.StubVirtualFile
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawPersistenceService
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import com.swaroop.excalidraw.plugin.persistence.Scene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for [PngSceneDocument] — the `.excalidraw.png` [SceneDocument] adapter.
 * Both [SceneDocument.load] and [SceneDocument.save] round-trip through the bridge
 * asynchronously; [ExcalidrawJsBridge.simulatePngExtracted] / [ExcalidrawJsBridge.simulatePngExported]
 * drive the callbacks the same way the real JBCefJSQuery handler would in production.
 */
class PngSceneDocumentTest {

    private val stubPngBytes = ByteArray(8) { i -> if (i == 0) 0x89.toByte() else 0 }

    private class RecordingPersistenceService(
        private val real: ScenePersistence = ExcalidrawPersistenceService()
    ) : ScenePersistence {
        var writePngSceneCallCount = 0
        var lastWrittenBase64: String? = null

        override fun readScene(file: VirtualFile) = real.readScene(file)
        override fun readSceneOrNew(file: VirtualFile) = real.readSceneOrNew(file)

        override fun writeScene(file: VirtualFile, scene: Scene) = real.writeScene(file, scene)

        override fun writePngScene(file: VirtualFile, base64Png: String) {
            writePngSceneCallCount++
            lastWrittenBase64 = base64Png
        }
    }

    // -------------------------------------------------------------------------
    // load
    // -------------------------------------------------------------------------

    @Test
    fun `load injects requestPngExtract and reports LoadedAndBaselined on extraction success`() {
        val capturedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val document = PngSceneDocument(ExcalidrawPersistenceService())

        var result: SceneLoadResult? = null
        document.load(file, bridge) { result = it }

        assertTrue(capturedJs.any { it.contains("__excalidrawLoadPng__") },
            "load must inject requestPngExtract JS. Got: $capturedJs")
        assertNull(result, "result must not be reported until the async extraction completes")

        val extractedScene = """{"type":"excalidraw","elements":[],"appState":{}}"""
        bridge.simulatePngExtracted(
            """{"type":"pngExtracted","sceneJson":${Gson().toJson(extractedScene)}}"""
        )

        val expected = Scene("excalidraw", 2, null, JsonArray(), JsonObject(), null)
        assertEquals(SceneLoadResult.LoadedAndBaselined(expected), result)
    }

    @Test
    fun `load reports LoadedAndBaselined with an empty scene on extraction failure`() {
        val bridge = ExcalidrawJsBridge.createForTest(injector = { _ -> })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val document = PngSceneDocument(ExcalidrawPersistenceService())

        var result: SceneLoadResult? = null
        document.load(file, bridge) { result = it }

        bridge.simulatePngExtracted("""{"type":"pngExtracted","error":"No Excalidraw scene found"}""")

        assertTrue(result is SceneLoadResult.LoadedAndBaselined,
            "extraction failure must still open a blank, armed drawing, got: $result")
        assertEquals(0, (result as SceneLoadResult.LoadedAndBaselined).scene.elements.size())
    }

    // -------------------------------------------------------------------------
    // save
    // -------------------------------------------------------------------------

    @Test
    fun `save before extraction reports Skipped and does not touch the bridge`() {
        val capturedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val document = PngSceneDocument(ExcalidrawPersistenceService())

        var result: SceneSaveResult? = null
        document.save(file, Scene("excalidraw", 2, null, JsonArray(), JsonObject(), null), bridge) { result = it }

        assertEquals(SceneSaveResult.Skipped, result)
        assertTrue(capturedJs.none { it.contains("__excalidrawExportPng__") },
            "a Skipped save must not inject requestPngExport JS")
    }

    @Test
    fun `save after successful extraction injects requestPngExport and writes on success`() {
        val capturedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val fakePersistence = RecordingPersistenceService()
        val document = PngSceneDocument(fakePersistence)

        document.load(file, bridge) { }
        bridge.simulatePngExtracted(
            """{"type":"pngExtracted","sceneJson":${Gson().toJson(
                """{"type":"excalidraw","elements":[],"appState":{}}"""
            )}}"""
        )

        var result: SceneSaveResult? = null
        document.save(file, Scene("excalidraw", 2, null, JsonArray(), JsonObject(), null), bridge) { result = it }

        assertTrue(capturedJs.any { it.contains("__excalidrawExportPng__") },
            "armed save must inject requestPngExport JS. Got: $capturedJs")

        val validBase64Png =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVQI12NgAAIABQAABjE+ibYAAAAASUVORK5CYII="
        bridge.simulatePngExported("""{"type":"pngExported","base64Png":"$validBase64Png"}""")

        assertEquals(1, fakePersistence.writePngSceneCallCount)
        assertEquals(SceneSaveResult.Saved, result)
    }

    @Test
    fun `save after successful extraction reports Failed on export error without writing`() {
        val bridge = ExcalidrawJsBridge.createForTest(injector = { _ -> })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val fakePersistence = RecordingPersistenceService()
        val document = PngSceneDocument(fakePersistence)

        document.load(file, bridge) { }
        bridge.simulatePngExtracted(
            """{"type":"pngExtracted","sceneJson":${Gson().toJson(
                """{"type":"excalidraw","elements":[],"appState":{}}"""
            )}}"""
        )

        var result: SceneSaveResult? = null
        document.save(file, Scene("excalidraw", 2, null, JsonArray(), JsonObject(), null), bridge) { result = it }
        bridge.simulatePngExported("""{"type":"pngExported","error":"Export failed"}""")

        assertEquals(0, fakePersistence.writePngSceneCallCount)
        assertEquals(SceneSaveResult.Failed("Export failed"), result)
    }

    @Test
    fun `save renders the png at the configured scale`() {
        val capturedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val document = PngSceneDocument(RecordingPersistenceService(), pngScale = { 3 })

        document.load(file, bridge) { }
        bridge.simulatePngExtracted(
            """{"type":"pngExtracted","sceneJson":${Gson().toJson(
                """{"type":"excalidraw","elements":[],"appState":{}}"""
            )}}"""
        )
        document.save(file, Scene("excalidraw", 2, null, JsonArray(), JsonObject(), null), bridge) { }

        val exportCall = capturedJs.last { it.contains("__excalidrawExportPng__") }
        assertTrue(Regex(""", 3, \d+\);$""").containsMatchIn(exportCall), "PNG export must use the configured scale: $exportCall")
    }
    // -------------------------------------------------------------------------
    // Overlapping saves (specs/tla/PngAutosave.tla: QuiescentSaved, NoRollback)
    // -------------------------------------------------------------------------

    private fun sceneWith(id: String): Scene = Scene(
        "excalidraw", 2, null,
        JsonArray().apply { add(JsonObject().apply { addProperty("id", id) }) },
        JsonObject(), null
    )

    private fun extractedDocument(
        capturedJs: MutableList<String>,
        persistence: RecordingPersistenceService
    ): Triple<PngSceneDocument, ExcalidrawJsBridge, StubVirtualFile> {
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })
        val file = StubVirtualFile("scene.excalidraw.png", stubPngBytes)
        val document = PngSceneDocument(persistence)
        document.load(file, bridge) { }
        bridge.simulatePngExtracted(
            """{"type":"pngExtracted","sceneJson":${Gson().toJson(
                """{"type":"excalidraw","elements":[],"appState":{}}"""
            )}}"""
        )
        return Triple(document, bridge, file)
    }

    private fun exportCalls(capturedJs: List<String>) = capturedJs.filter { it.contains("__excalidrawExportPng__") }

    @Test
    fun `overlapping saves write the newest scene last and drop no result`() {
        val capturedJs = mutableListOf<String>()
        val persistence = RecordingPersistenceService()
        val (document, bridge, file) = extractedDocument(capturedJs, persistence)
        val results = mutableListOf<SceneSaveResult>()

        document.save(file, sceneWith("first"), bridge) { results.add(it) }
        document.save(file, sceneWith("second"), bridge) { results.add(it) }

        assertEquals(1, exportCalls(capturedJs).size, "only one PNG render may be in flight at a time")

        bridge.simulatePngExported("""{"type":"pngExported","base64Png":"UE5HMQ=="}""")
        assertEquals("UE5HMQ==", persistence.lastWrittenBase64)
        assertEquals(2, exportCalls(capturedJs).size, "the queued save starts after the first result")
        assertTrue(exportCalls(capturedJs).last().contains("second"), "the queued save renders the newer scene")

        bridge.simulatePngExported("""{"type":"pngExported","base64Png":"UE5HMg=="}""")
        assertEquals("UE5HMg==", persistence.lastWrittenBase64, "the file must end at the newest scene")
        assertEquals(listOf<SceneSaveResult>(SceneSaveResult.Saved, SceneSaveResult.Saved), results)
    }

    @Test
    fun `saves queued behind an in-flight render are merged into the newest one`() {
        val capturedJs = mutableListOf<String>()
        val persistence = RecordingPersistenceService()
        val (document, bridge, file) = extractedDocument(capturedJs, persistence)
        val results = mutableListOf<Pair<String, SceneSaveResult>>()

        document.save(file, sceneWith("first"), bridge) { results.add("first" to it) }
        document.save(file, sceneWith("second"), bridge) { results.add("second" to it) }
        document.save(file, sceneWith("third"), bridge) { results.add("third" to it) }

        assertEquals(listOf("second" to SceneSaveResult.Skipped), results, "a superseded queued save is skipped")

        bridge.simulatePngExported("""{"type":"pngExported","base64Png":"UE5HMQ=="}""")
        assertEquals(2, exportCalls(capturedJs).size)
        assertTrue(exportCalls(capturedJs).last().contains("third"))

        bridge.simulatePngExported("""{"type":"pngExported","base64Png":"UE5HMw=="}""")
        assertEquals("UE5HMw==", persistence.lastWrittenBase64)
        assertEquals(2, persistence.writePngSceneCallCount)
    }

    @Test
    fun `a save still rendering when the file is reloaded is not written`() {
        val capturedJs = mutableListOf<String>()
        val persistence = RecordingPersistenceService()
        val (document, bridge, file) = extractedDocument(capturedJs, persistence)
        val results = mutableListOf<SceneSaveResult>()

        document.save(file, sceneWith("stale"), bridge) { results.add(it) }
        document.load(file, bridge) { }   // file changed outside the editor -> reload
        bridge.simulatePngExported("""{"type":"pngExported","base64Png":"U1RBTEU="}""")

        assertEquals(0, persistence.writePngSceneCallCount,
            "a render of the old canvas must not overwrite the reloaded file (specs/tla/ExternalChange.tla)")
        assertEquals(listOf<SceneSaveResult>(SceneSaveResult.Skipped), results)
    }

    // -------------------------------------------------------------------------
    // Saving without the browser (editor closing, specs/tla/CloseFlush.tla)
    // -------------------------------------------------------------------------

    @Test
    fun `saveWithoutBrowser embeds the scene into the existing png in Kotlin`() {
        val persistence = RecordingPersistenceService()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { })
        val file = StubVirtualFile("scene.excalidraw.png", com.swaroop.excalidraw.plugin.persistence.PngSceneEmbedderTest.BASE_PNG)
        val document = PngSceneDocument(persistence)
        document.load(file, bridge) { }
        bridge.simulatePngExtracted("""{"type":"pngExtracted","error":"No Excalidraw scene found"}""")

        val result = document.saveWithoutBrowser(file, sceneWith("closing"))

        assertEquals(SceneSaveResult.Saved, result)
        val written = java.util.Base64.getDecoder().decode(persistence.lastWrittenBase64)
        assertTrue(com.swaroop.excalidraw.plugin.persistence.PngSceneEmbedder.extract(written)!!.contains("closing"))
    }

    @Test
    fun `saveWithoutBrowser before extraction writes nothing`() {
        val persistence = RecordingPersistenceService()
        val file = StubVirtualFile("scene.excalidraw.png", com.swaroop.excalidraw.plugin.persistence.PngSceneEmbedderTest.BASE_PNG)

        val result = PngSceneDocument(persistence).saveWithoutBrowser(file, sceneWith("x"))

        assertEquals(SceneSaveResult.Skipped, result)
        assertEquals(0, persistence.writePngSceneCallCount)
    }
}
