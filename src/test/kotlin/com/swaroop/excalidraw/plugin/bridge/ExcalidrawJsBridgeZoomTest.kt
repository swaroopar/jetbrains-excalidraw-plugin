package com.swaroop.excalidraw.plugin.bridge

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExcalidrawJsBridgeZoomTest {

    @Test
    fun `zoomBy injects JS call to __excalidrawZoomBy__ with factor and point`() {
        val injectedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> injectedJs.add(js) })

        bridge.zoomBy(1.5, 100, 200)

        assertTrue(injectedJs.isNotEmpty(), "zoomBy must produce at least one JS injection")
        val js = injectedJs.last()
        assertTrue(
            js.contains("window.__excalidrawZoomBy__"),
            "injected JS must call window.__excalidrawZoomBy__: $js"
        )
        assertTrue(
            js.contains("1.5"),
            "injected JS must contain the multiplicative factor: $js"
        )
        assertTrue(
            js.contains("100") && js.contains("200"),
            "injected JS must contain the zoom point coordinates: $js"
        )
        assertFalse(
            js.contains("eval("),
            "A03: injected JS must not contain eval(): $js"
        )
    }

    @Test
    fun `zoomBy after dispose is a no-op`() {
        val injectedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> injectedJs.add(js) })

        bridge.dispose()
        bridge.zoomBy(1.5, 100, 200)

        assertTrue(injectedJs.isEmpty(), "zoomBy must not inject after dispose")
    }

    @Test
    fun `zoomBy with zoom-out factor injects the factor`() {
        val injectedJs = mutableListOf<String>()
        val bridge = ExcalidrawJsBridge.createForTest(injector = { js -> injectedJs.add(js) })

        bridge.zoomBy(0.5, 0, 0)

        assertTrue(injectedJs.isNotEmpty())
        val js = injectedJs.last()
        assertTrue(js.contains("0.5"), "injected JS must contain the zoom-out factor: $js")
    }
}
