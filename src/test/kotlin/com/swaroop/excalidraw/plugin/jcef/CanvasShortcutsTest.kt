package com.swaroop.excalidraw.plugin.jcef

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.event.InputEvent

class CanvasShortcutsTest {

    private val cmdMac = InputEvent.META_DOWN_MASK
    private val cmdOther = InputEvent.CTRL_DOWN_MASK

    @Test
    fun `no two shortcuts share a key stroke on either platform`() {
        for ((isMac, mask) in listOf(true to cmdMac, false to cmdOther)) {
            val strokes = CanvasShortcuts.all(isMac).map { it.keyStroke(mask) }
            assertEquals(strokes.size, strokes.toSet().size, "duplicate key stroke (mac=$isMac)")
        }
    }

    @Test
    fun `mac replay uses meta, others use ctrl`() {
        val duplicate = CanvasShortcuts.all(true).first { it.jsCode == "KeyD" }
        assertTrue(duplicate.replayScript(true).contains("metaKey: true, ctrlKey: false"))
        assertTrue(duplicate.replayScript(false).contains("metaKey: false, ctrlKey: true"))
    }

    @Test
    fun `ungroup is cmd shift G`() {
        val ungroup = CanvasShortcuts.all(true).first { it.jsCode == "KeyG" && it.shift }
        val stroke = ungroup.keyStroke(cmdMac)
        assertTrue(stroke.modifiers and InputEvent.SHIFT_DOWN_MASK != 0)
        assertTrue(ungroup.replayScript(true).contains("shiftKey: true"))
    }

    @Test
    fun `send to back differs by platform like Excalidraw`() {
        val mac = CanvasShortcuts.all(true).first { it.jsCode == "BracketLeft" && it.alt }
        assertTrue(mac.replayScript(true).contains("altKey: true"))
        val other = CanvasShortcuts.all(false).first { it.jsCode == "BracketLeft" && it.shift }
        assertTrue(other.replayScript(false).contains("shiftKey: true"))
    }

    @Test
    fun `redo keys only added off macOS`() {
        assertTrue(CanvasShortcuts.all(false).any { it.jsCode == "KeyY" })
        assertTrue(CanvasShortcuts.all(true).none { it.jsCode == "KeyY" })
    }
}
