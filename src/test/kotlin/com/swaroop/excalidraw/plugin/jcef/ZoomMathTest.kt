package com.swaroop.excalidraw.plugin.jcef

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ZoomMathTest {

    @Test
    fun `scaleForDelta with positive delta gives 1 plus delta`() {
        assertEquals(1.1, ZoomMath.scaleForDelta(0.1), 0.0001)
        assertEquals(1.5, ZoomMath.scaleForDelta(0.5), 0.0001)
    }

    @Test
    fun `scaleForDelta with negative delta gives 1 over 1 minus delta`() {
        assertEquals(1.0 / 1.1, ZoomMath.scaleForDelta(-0.1), 0.0001)
        assertEquals(1.0 / 1.5, ZoomMath.scaleForDelta(-0.5), 0.0001)
    }

    @Test
    fun `scaleForDelta with zero delta gives 1`() {
        assertEquals(1.0, ZoomMath.scaleForDelta(0.0), 0.0001)
    }
}
