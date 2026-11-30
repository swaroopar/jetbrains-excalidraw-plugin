package com.swaroop.excalidraw.plugin.editor

import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.editor.autosave.ManualScheduler
import com.swaroop.excalidraw.plugin.jcef.ExcalidrawJcefHost
import com.swaroop.excalidraw.plugin.jcef.FakeCefBrowserHandle
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawPersistenceService
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import com.intellij.openapi.vfs.VirtualFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for [ExcalidrawFileEditor] async PNG-save path (task-07-008).
 *
 * Acceptance criteria (AC-E6-02):
 *   - onSceneChanged + a flushed [ManualScheduler] on a .excalidraw.png file injects
 *     __excalidrawExportPng__ into the JS bridge (not __excalidrawLoadScene__).
 *   - After simulatePngExported with a valid base64Png payload, writePngScene
 *     is invoked; the decoded bytes begin with PNG magic byte 0x89.
 *   - _modified is cleared to false after successful writePngScene.
 *   - On error (msg.error != null): writePngScene is NOT called; _modified
 *     remains true (no write on error).
 *
 * All tests use createForTest factories — no JCEF runtime required.
 * No MockK, no Mockito. Plain JUnit 5.
 */
class PngEditorSaveTest {

    // -------------------------------------------------------------------------
    // Fake persistence service that records writePngScene calls
    // -------------------------------------------------------------------------

    /**
     * In-test [ScenePersistence] fake — satisfies the port directly instead of
     * subclassing production code. Overrides both [writeScene] and [writePngScene]
     * to record calls without requiring a live IntelliJ Application or
     * FileDocumentManager; reads delegate to a real [ExcalidrawPersistenceService]
     * since this test never exercises the read path.
     */
    private class FakePersistenceService(
        private val real: ScenePersistence = ExcalidrawPersistenceService()
    ) : ScenePersistence {
        var writePngSceneCallCount: Int = 0
        var writtenPngBytes: ByteArray? = null
        var writeSceneCallCount: Int = 0

        override fun readScene(file: VirtualFile) = real.readScene(file)
        override fun readSceneOrNew(file: VirtualFile) = real.readSceneOrNew(file)

        override fun writeScene(file: VirtualFile, scene: Scene) {
            writeSceneCallCount++
        }

        override fun writePngScene(file: VirtualFile, base64Png: String) {
            writePngSceneCallCount++
            writtenPngBytes = java.util.Base64.getDecoder().decode(base64Png)
        }
    }

    // -------------------------------------------------------------------------
    // A tiny 1x1 PNG with an embedded Excalidraw scene (base64-encoded).
    // This is a real minimal PNG produced by Excalidraw with exportEmbedScene:true.
    // For testing purposes we use a known valid base64 string that starts with
    // the PNG magic header bytes (0x89 50 4E 47 0D 0A 1A 0A).
    // -------------------------------------------------------------------------

    /**
     * Minimal base64-encoded PNG that starts with PNG magic bytes (0x89 ...).
     * Used to verify that writePngScene decodes the bytes correctly and that
     * the first byte is 0x89 (PNG magic).
     */
    private val validBase64Png =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVQI12NgAAIABQ" +
        "AABjE+ibYAAAAASUVORK5CYII="

    // -------------------------------------------------------------------------
    // Helper: build a PNG editor with fake persistence and a manual scheduler
    // -------------------------------------------------------------------------

    private data class TestEditor(
        val editor: ExcalidrawFileEditor,
        val bridge: ExcalidrawJsBridge,
        val fakePersistence: FakePersistenceService,
        val scheduler: ManualScheduler
    )

    /**
     * Builds a [ExcalidrawFileEditor] for a .excalidraw.png file, wired for
     * debounce testing with a [FakePersistenceService] and a [ManualScheduler].
     */
    private fun buildPngEditor(
        fileName: String = "save.excalidraw.png",
        pngBytes: ByteArray = ByteArray(8) { i -> if (i == 0) 0x89.toByte() else 0 }
    ): TestEditor {
        val fakePersistence = FakePersistenceService()
        val scheduler = ManualScheduler()

        val capturedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })

        val file = StubVirtualFile(fileName, pngBytes)
        val stubHostHandle = FakeCefBrowserHandle()
        val stubHost = ExcalidrawJcefHost.createForTest(stubHostHandle)

        val editor = ExcalidrawFileEditor.createForTest(
            file = file,
            jcefHost = stubHost,
            bridge = bridge,
            persistenceService = fakePersistence,
            notifier = { _ -> },
            scheduler = scheduler
        )

        // Arm the PNG editor through the realistic open path: fire loadEnd, then deliver a
        // successful extraction. This arms the autosave controller and seeds the baseline
        // from the extracted scene (one __baseline__ element), so the empty-elements edit the
        // tests fire afterwards counts as a genuine change. Without this, autosave stays
        // disabled — a .excalidraw.png whose scene was never extracted must never be
        // overwritten.
        stubHostHandle.simulateLoadEnd()
        bridge.simulatePageReady()  // React mounted (see PageReadyHandshakeTest)
        bridge.simulateSceneLoaded()  // page applied the scene (JSON load ack)
        bridge.simulatePngExtracted(EXTRACTED_BASELINE_PAYLOAD)
        return TestEditor(editor, bridge, fakePersistence, scheduler)
    }

    private companion object {
        // Unedited-baseline scene-change (mirrors the initial onChange on scene load) used
        // by the plain-.excalidraw (JSON) regression test, which is not PNG-gated.
        const val BASELINE_PAYLOAD =
            """{"type":"sceneChange","elements":[{"type":"__baseline__"}],"appState":{}}"""

        // A successful PNG extraction carrying one __baseline__ element. Delivering it arms
        // autosave and seeds the change-detection baseline; the tests' empty-elements payload
        // differs from it and therefore registers as a real edit.
        val EXTRACTED_BASELINE_PAYLOAD: String =
            """{"type":"pngExtracted","sceneJson":${com.google.gson.Gson().toJson(
                """{"type":"excalidraw","elements":[{"type":"__baseline__"}],"appState":{}}"""
            )}}"""
    }

    // -------------------------------------------------------------------------
    // Test 1 (AC-E6-02): scheduleAutosave on PNG injects __excalidrawExportPng__
    // -------------------------------------------------------------------------

    /**
     * AC-E6-02 (part A): After onSceneChanged + flushing the scheduler on a
     * .excalidraw.png file, at least one injected JS string must contain
     * "__excalidrawExportPng__".
     *
     * The .excalidraw path must NOT be taken — __excalidrawLoadScene__ must not
     * appear in the autosave JS calls.
     */
    @Test
    fun `autosave on png file injects requestPngExport JS with EXPORT_PNG_FN`() {
        val capturedJs = mutableListOf<String>()
        val scheduler = ManualScheduler()
        val fakePersistence = FakePersistenceService()

        val file = StubVirtualFile("save.excalidraw.png",
            ByteArray(8) { i -> if (i == 0) 0x89.toByte() else 0 })
        val stubHostHandle = FakeCefBrowserHandle()
        val stubHost = ExcalidrawJcefHost.createForTest(stubHostHandle)

        val bridgeForScene = ExcalidrawJsBridge.createForTest(injector = { js -> capturedJs.add(js) })

        val editor = ExcalidrawFileEditor.createForTest(
            file = file,
            jcefHost = stubHost,
            bridge = bridgeForScene,
            persistenceService = fakePersistence,
            notifier = { _ -> },
            scheduler = scheduler
        )
        // Arm via the realistic open path before exercising autosave.
        stubHostHandle.simulateLoadEnd()
        bridgeForScene.simulatePageReady()  // React mounted (see PageReadyHandshakeTest)
        bridgeForScene.simulateSceneLoaded()  // page applied the scene (JSON load ack)
        bridgeForScene.simulatePngExtracted(EXTRACTED_BASELINE_PAYLOAD)

        // Trigger a scene change so currentSceneJson is set
        val scenePayload =
            """{"type":"sceneChange","elements":[],"appState":{"viewBackgroundColor":"#ffffff"}}"""
        bridgeForScene.simulateSceneChange(scenePayload)

        // Flush the scheduler — this should inject __excalidrawExportPng__
        scheduler.flush()

        assertTrue(
            capturedJs.any { it.contains("__excalidrawExportPng__") },
            "autosave on .excalidraw.png must inject __excalidrawExportPng__. Got: $capturedJs"
        )

        // The .excalidraw (JSON) path must NOT be taken
        assertFalse(
            capturedJs.any { it.contains("__excalidrawLoadScene__") },
            "PNG save path must NOT inject __excalidrawLoadScene__. Got: $capturedJs"
        )

        editor.dispose()
    }

    // -------------------------------------------------------------------------
    // Test 2 (AC-E6-02): writePngScene called after simulatePngExported success
    // -------------------------------------------------------------------------

    /**
     * AC-E6-02 (part B): After simulatePngExported with a valid base64Png payload,
     * writePngScene must be called exactly once; the decoded bytes must start with
     * the PNG magic byte 0x89.
     */
    @Test
    fun `simulatePngExported success calls writePngScene and bytes start with PNG magic`() {
        val (editor, bridge, fakePersistence, scheduler) = buildPngEditor()

        // Set currentSceneJson via a scene change event
        val scenePayload =
            """{"type":"sceneChange","elements":[],"appState":{"viewBackgroundColor":"#ffffff"}}"""
        bridge.simulateSceneChange(scenePayload)

        // Flush the scheduler to trigger the PNG export request
        scheduler.flush()

        // Simulate the JS side returning the PNG export result
        bridge.simulatePngExported(
            """{"type":"pngExported","base64Png":"$validBase64Png"}"""
        )

        assertEquals(
            1,
            fakePersistence.writePngSceneCallCount,
            "writePngScene must be called exactly once after successful simulatePngExported (AC-E6-02)"
        )

        val bytes = fakePersistence.writtenPngBytes
        assertNotNull(bytes, "writtenPngBytes must not be null after successful export")
        assertEquals(
            0x89.toByte(),
            bytes!![0],
            "First byte of written PNG must be 0x89 (PNG magic byte) (AC-E6-02)"
        )

        editor.dispose()
    }

    // -------------------------------------------------------------------------
    // Test 3 (AC-E6-02): _modified cleared after successful writePngScene
    // -------------------------------------------------------------------------

    /**
     * AC-E6-02 (modified flag): After a successful PNG export + writePngScene,
     * isModified() must return false (the file has been saved).
     */
    @Test
    fun `isModified is false after successful PNG export and write`() {
        val (editor, bridge, _, scheduler) = buildPngEditor()

        val scenePayload =
            """{"type":"sceneChange","elements":[],"appState":{"viewBackgroundColor":"#ffffff"}}"""
        bridge.simulateSceneChange(scenePayload)

        assertTrue(editor.isModified(), "isModified must be true after scene change (pre-save)")

        scheduler.flush()

        // Simulate success
        bridge.simulatePngExported(
            """{"type":"pngExported","base64Png":"$validBase64Png"}"""
        )

        assertFalse(
            editor.isModified(),
            "isModified must be false after successful PNG export and write (AC-E6-02)"
        )

        editor.dispose()
    }

    // -------------------------------------------------------------------------
    // Test 4 (AC-E6-02 error): error → no writePngScene, _modified stays true
    // -------------------------------------------------------------------------

    /**
     * AC-E6-02 (error path): When simulatePngExported contains error != null,
     * writePngScene must NOT be called, and isModified() must remain true
     * (the file was not saved due to the error).
     */
    @Test
    fun `simulatePngExported error does not call writePngScene and modified stays true`() {
        val notifierCalls = mutableListOf<String>()
        val fakePersistence = FakePersistenceService()
        val scheduler = ManualScheduler()

        val bridge = ExcalidrawJsBridge.createForTest(injector = { _ -> })

        val file = StubVirtualFile("save.excalidraw.png",
            ByteArray(8) { i -> if (i == 0) 0x89.toByte() else 0 })
        val stubHostHandle = FakeCefBrowserHandle()
        val stubHost = ExcalidrawJcefHost.createForTest(stubHostHandle)

        val editor = ExcalidrawFileEditor.createForTest(
            file = file,
            jcefHost = stubHost,
            bridge = bridge,
            persistenceService = fakePersistence,
            notifier = { msg -> notifierCalls.add(msg) },
            scheduler = scheduler
        )
        // Arm via the realistic open path before exercising autosave.
        stubHostHandle.simulateLoadEnd()
        bridge.simulatePageReady()  // React mounted (see PageReadyHandshakeTest)
        bridge.simulateSceneLoaded()  // page applied the scene (JSON load ack)
        bridge.simulatePngExtracted(EXTRACTED_BASELINE_PAYLOAD)

        // Set currentSceneJson
        val scenePayload =
            """{"type":"sceneChange","elements":[],"appState":{"viewBackgroundColor":"#ffffff"}}"""
        bridge.simulateSceneChange(scenePayload)

        scheduler.flush()

        // Simulate export error
        bridge.simulatePngExported(
            """{"type":"pngExported","error":"Export failed: canvas is empty"}"""
        )

        assertEquals(
            0,
            fakePersistence.writePngSceneCallCount,
            "writePngScene must NOT be called when pngExported contains an error (AC-E6-02)"
        )

        assertTrue(
            editor.isModified(),
            "isModified must remain true when PNG export fails (file not saved)"
        )

        editor.dispose()
    }

    // -------------------------------------------------------------------------
    // Test 5: .excalidraw file still uses existing writeScene (regression)
    // -------------------------------------------------------------------------

    /**
     * Regression: A plain .excalidraw file must still use the synchronous
     * writeScene path — writePngScene must NOT be called.
     */
    @Test
    fun `autosave on excalidraw file uses writeScene not writePngScene`() {
        val fakePersistence = FakePersistenceService()
        val scheduler = ManualScheduler()

        val bridge = ExcalidrawJsBridge.createForTest(injector = { _ -> })

        // Blank content: readSceneOrNew opens it as a fresh blank canvas, so fireLoadEnd()
        // below succeeds and arms the autosave controller.
        val file = StubVirtualFile("diagram.excalidraw", "".toByteArray(Charsets.UTF_8))
        val stubHostHandle = FakeCefBrowserHandle()
        val stubHost = ExcalidrawJcefHost.createForTest(stubHostHandle)

        val editor = ExcalidrawFileEditor.createForTest(
            file = file,
            jcefHost = stubHost,
            bridge = bridge,
            persistenceService = fakePersistence,
            notifier = { _ -> },
            scheduler = scheduler
        )
        stubHostHandle.simulateLoadEnd()
        bridge.simulatePageReady()  // React mounted (see PageReadyHandshakeTest)
        bridge.simulateSceneLoaded()  // page applied the scene (JSON load ack)
        bridge.simulateSceneChange(BASELINE_PAYLOAD)

        val scenePayload =
            """{"type":"sceneChange","elements":[],"appState":{"viewBackgroundColor":"#ffffff"}}"""
        bridge.simulateSceneChange(scenePayload)
        scheduler.flush()

        assertEquals(
            1,
            fakePersistence.writeSceneCallCount,
            ".excalidraw file must use writeScene (existing path, regression)"
        )
        assertEquals(
            0,
            fakePersistence.writePngSceneCallCount,
            ".excalidraw file must NOT call writePngScene (regression)"
        )

        editor.dispose()
    }

    // -------------------------------------------------------------------------
    // Test 6 (regression): opening a scene-less PNG is non-destructive
    // -------------------------------------------------------------------------

    /**
     * Regression — opening a `.excalidraw.png` with no embedded scene (a plain raster)
     * must not rewrite the file on open. The file opens as a blank, editable drawing
     * (the JS side clears the canvas to empty), so the only scene-change event that
     * arrives is the empty-canvas echo, which matches the empty baseline and must not
     * trigger an autosave.
     *
     * Before this work, the first onChange seeded an empty baseline and a later stale
     * onChange looked like a user edit, so autosave re-rasterised the wrong scene over
     * the user's image — destroying it and making the file "render old/wrong elements".
     * Now a write happens only when the user actually draws (covered by the integration
     * test); merely opening leaves the file byte-for-byte untouched.
     */
    @Test
    fun `opening a scene-less png does not write the file`() {
        val fakePersistence = FakePersistenceService()
        val scheduler = ManualScheduler()

        val bridge = ExcalidrawJsBridge.createForTest(injector = { _ -> })

        val file = StubVirtualFile(
            "foreign.excalidraw.png",
            ByteArray(8) { i -> if (i == 0) 0x89.toByte() else 0 }
        )
        val stubHostHandle = FakeCefBrowserHandle()
        val stubHost = ExcalidrawJcefHost.createForTest(stubHostHandle)

        val editor = ExcalidrawFileEditor.createForTest(
            file = file,
            jcefHost = stubHost,
            bridge = bridge,
            persistenceService = fakePersistence,
            notifier = { _ -> },
            scheduler = scheduler
        )

        // Open path: loadEnd fires, extraction FAILS (no embedded scene) → blank canvas.
        stubHostHandle.simulateLoadEnd()
        bridge.simulatePageReady()  // React mounted (see PageReadyHandshakeTest)
        bridge.simulateSceneLoaded()  // page applied the scene (JSON load ack)
        bridge.simulatePngExtracted(
            """{"type":"pngExtracted","error":"No Excalidraw scene found"}"""
        )

        // The JS side cleared the canvas to empty; its onChange echo carries no elements.
        bridge.simulateSceneChange(
            """{"type":"sceneChange","elements":[],"appState":{}}"""
        )

        scheduler.flush()

        assertEquals(
            0,
            fakePersistence.writePngSceneCallCount,
            "Merely opening a scene-less .excalidraw.png must not overwrite it"
        )
        assertFalse(
            editor.isModified(),
            "Opening a scene-less PNG (empty canvas) must not mark the editor modified"
        )

        editor.dispose()
    }
}
