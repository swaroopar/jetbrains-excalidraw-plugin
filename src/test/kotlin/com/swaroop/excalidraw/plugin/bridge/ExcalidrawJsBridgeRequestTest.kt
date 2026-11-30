package com.swaroop.excalidraw.plugin.bridge

import com.swaroop.excalidraw.plugin.export.ExportMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Export/PNG requests carry an id that the page echoes back, and time out if the
 * page never answers (renderer crash, page reload) so later requests are not stuck
 * behind them forever. A reply that arrives after its request timed out is ignored
 * instead of being handed to the next caller.
 */
class ExcalidrawJsBridgeRequestTest {

    /** Timeouts that fire only when the test says so. */
    private class ManualTimeouts : TimeoutScheduler {
        val pending = mutableListOf<() -> Unit>()
        override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
            pending.add(action)
            return { pending.remove(action) }
        }
        fun fireAll() = pending.toList().forEach { it() }
    }

    private fun bridge(js: MutableList<String>, timeouts: TimeoutScheduler) =
        ExcalidrawJsBridge.createForTest(injector = { js.add(it) }, timeouts = timeouts)

    @Test
    fun `png export passes a request id that routes the reply`() {
        val js = mutableListOf<String>()
        val b = bridge(js, ManualTimeouts())
        var got: BridgeMessage.PngExported? = null

        b.exportPngScene("{}", 2) { got = it }

        val call = js.last { it.contains(ExcalidrawJsBridge.EXPORT_PNG_FN) }
        assertTrue(call.endsWith(", 2, 1);"), "scale then request id: $call")
        b.simulatePngExported("""{"type":"pngExported","base64Png":"QQ==","requestId":1}""")
        assertEquals("QQ==", got?.base64Png)
    }

    @Test
    fun `a png export the page never answers times out and the next one starts`() {
        val js = mutableListOf<String>()
        val timeouts = ManualTimeouts()
        val b = bridge(js, timeouts)
        val results = mutableListOf<BridgeMessage.PngExported>()

        b.exportPngScene("{}", 1) { results.add(it) }
        b.exportPngScene("{}", 1) { results.add(it) }
        assertEquals(1, js.count { it.contains(ExcalidrawJsBridge.EXPORT_PNG_FN) })

        timeouts.fireAll()

        assertEquals(1, results.size)
        assertNull(results[0].base64Png)
        assertTrue(results[0].error!!.contains("timed out"))
        assertEquals(2, js.count { it.contains(ExcalidrawJsBridge.EXPORT_PNG_FN) }, "the queued request must start")

        // The first request's reply arrives late: it must not be handed to the second caller.
        b.simulatePngExported("""{"type":"pngExported","base64Png":"TEFURQ==","requestId":1}""")
        assertEquals(1, results.size)

        b.simulatePngExported("""{"type":"pngExported","base64Png":"T0s=","requestId":2}""")
        assertEquals("T0s=", results.last().base64Png)
    }

    @Test
    fun `an export the page never answers times out with an error`() {
        val js = mutableListOf<String>()
        val timeouts = ManualTimeouts()
        val b = bridge(js, timeouts)
        var got: ExportMessage.ExportResult? = null

        b.exportCanvas("svg", 1.0) { got = it }
        assertTrue(js.last { it.contains(ExcalidrawJsBridge.EXPORT_FN) }.endsWith(", 1);"), "request id: ${js.last()}")
        timeouts.fireAll()

        assertTrue(got!!.error!!.contains("timed out"))
    }

    @Test
    fun `a reply removes the pending timeout`() {
        val timeouts = ManualTimeouts()
        val b = bridge(mutableListOf(), timeouts)

        b.exportCanvas("svg", 1.0) { }
        b.simulateExportResult("""{"type":"exportResult","format":"svg","data":"<svg/>","requestId":1}""")

        assertTrue(timeouts.pending.isEmpty())
    }
}
