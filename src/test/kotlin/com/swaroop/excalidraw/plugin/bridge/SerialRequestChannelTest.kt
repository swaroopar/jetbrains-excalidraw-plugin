package com.swaroop.excalidraw.plugin.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SerialRequestChannelTest {

    private class ManualTimeouts : TimeoutScheduler {
        val pending = mutableListOf<() -> Unit>()
        override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
            pending.add(action)
            return { pending.remove(action) }
        }
        fun fireAll() = pending.toList().forEach { it() }
    }

    private val timeouts = ManualTimeouts()
    private val channel = SerialRequestChannel(timeouts, 1000L) { "timeout" }
    private val sent = mutableListOf<Long>()
    private val results = mutableListOf<String>()

    private fun submit(label: String) =
        channel.submit({ results.add("$label:$it") }) { sent.add(it) }

    @Test
    fun `first request is sent immediately with id 1`() {
        submit("a")
        assertEquals(listOf(1L), sent)
    }

    @Test
    fun `second request waits until first completes`() {
        submit("a")
        submit("b")
        assertEquals(listOf(1L), sent)

        channel.deliver(1L, "ra")

        assertEquals(listOf(1L, 2L), sent)
        assertEquals(listOf("a:ra"), results)
    }

    @Test
    fun `queued requests run in FIFO order`() {
        submit("a")
        submit("b")
        submit("c")
        channel.deliver(1L, "1")
        channel.deliver(2L, "2")
        channel.deliver(3L, "3")

        assertEquals(listOf("a:1", "b:2", "c:3"), results)
        assertEquals(listOf(1L, 2L, 3L), sent)
    }

    @Test
    fun `null id completes the request in flight`() {
        submit("a")
        channel.deliver(null, "r")
        assertEquals(listOf("a:r"), results)
    }

    @Test
    fun `mismatched id is dropped`() {
        submit("a")
        channel.deliver(99L, "stale")
        assertTrue(results.isEmpty())

        channel.deliver(1L, "ok")
        assertEquals(listOf("a:ok"), results)
    }

    @Test
    fun `deliver with nothing in flight is a no-op`() {
        channel.deliver(1L, "x")
        assertTrue(results.isEmpty())
    }

    @Test
    fun `timeout completes with timedOut value and starts the next request`() {
        submit("a")
        submit("b")

        timeouts.fireAll()

        assertEquals(listOf("a:timeout"), results)
        assertEquals(listOf(1L, 2L), sent)
    }

    @Test
    fun `late answer to a timed-out request is not given to the next caller`() {
        submit("a")
        submit("b")
        timeouts.fireAll()

        channel.deliver(1L, "late")

        assertEquals(listOf("a:timeout"), results)
        channel.deliver(2L, "rb")
        assertEquals(listOf("a:timeout", "b:rb"), results)
    }

    @Test
    fun `completing a request cancels its timeout`() {
        submit("a")
        channel.deliver(1L, "r")
        assertTrue(timeouts.pending.isEmpty())
    }

    @Test
    fun `clear drops in-flight and queued requests without delivering`() {
        submit("a")
        submit("b")

        channel.clear()
        channel.deliver(1L, "x")

        assertTrue(results.isEmpty())
        assertTrue(timeouts.pending.isEmpty())
        submit("c")
        assertEquals(2L, sent.last())
    }
}
