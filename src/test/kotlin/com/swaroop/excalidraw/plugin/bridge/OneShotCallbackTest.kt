package com.swaroop.excalidraw.plugin.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OneShotCallbackTest {

    @Test
    fun `deliver without a callback is a no-op`() {
        OneShotCallback<String>().deliver("x")
    }

    @Test
    fun `deliver invokes the callback with the value`() {
        val slot = OneShotCallback<String>()
        val got = mutableListOf<String>()
        slot.set { got.add(it) }

        slot.deliver("a")

        assertEquals(listOf("a"), got)
    }

    @Test
    fun `callback fires at most once`() {
        val slot = OneShotCallback<String>()
        val got = mutableListOf<String>()
        slot.set { got.add(it) }

        slot.deliver("a")
        slot.deliver("b")

        assertEquals(listOf("a"), got)
    }

    @Test
    fun `clear prevents delivery`() {
        val slot = OneShotCallback<String>()
        val got = mutableListOf<String>()
        slot.set { got.add(it) }

        slot.clear()
        slot.deliver("a")

        assertEquals(emptyList<String>(), got)
    }

    @Test
    fun `set replaces a pending callback`() {
        val slot = OneShotCallback<String>()
        val got = mutableListOf<String>()
        slot.set { got.add("old:$it") }
        slot.set { got.add("new:$it") }

        slot.deliver("a")

        assertEquals(listOf("new:a"), got)
    }

    @Test
    fun `slot can be reused after delivery`() {
        val slot = OneShotCallback<Int>()
        val got = mutableListOf<Int>()
        slot.set { got.add(it) }
        slot.deliver(1)
        slot.set { got.add(it) }
        slot.deliver(2)

        assertEquals(listOf(1, 2), got)
    }
}
