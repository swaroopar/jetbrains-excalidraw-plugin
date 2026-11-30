package com.swaroop.excalidraw.plugin.jcef

import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

/**
 * One Excalidraw keyboard shortcut that the IDE would otherwise swallow (Duplicate line,
 * Find next, Commit, Navigate back, ...) while the canvas has focus.
 *
 * The host registers an IDE action for [keyStroke] on the browser component (which wins over
 * the IDE's own binding there) and replays the key into the page via [replayScript].
 *
 * [cmd] means "Ctrl/⌘": ⌘ on macOS, Ctrl elsewhere — the same as Excalidraw's `CTRL_OR_CMD`.
 * [jsKey] and [jsCode] are the `KeyboardEvent.key` / `.code` values Excalidraw's `keyTest`s read.
 */
internal class CanvasShortcut(
    val awtKeyCode: Int,
    val jsKey: String,
    val jsCode: String,
    val shift: Boolean = false,
    val alt: Boolean = false,
) {
    /** The Swing key stroke, using [menuMask] for ⌘/Ctrl (`Toolkit.menuShortcutKeyMaskEx`). */
    fun keyStroke(menuMask: Int): KeyStroke {
        var mask = menuMask
        if (shift) mask = mask or InputEvent.SHIFT_DOWN_MASK
        if (alt) mask = mask or InputEvent.ALT_DOWN_MASK
        return KeyStroke.getKeyStroke(awtKeyCode, mask)
    }

    /**
     * Static JS that dispatches a `keydown`/`keyup` pair. Every value comes from the fixed
     * table below, never from page or user input, so nothing here is injectable.
     */
    fun replayScript(isMac: Boolean): String = """
        (function () {
          var opts = {
            key: '$jsKey', code: '$jsCode',
            keyCode: $awtKeyCode, which: $awtKeyCode,
            metaKey: $isMac, ctrlKey: ${!isMac}, shiftKey: $shift, altKey: $alt,
            bubbles: true, cancelable: true
          };
          var target = document.activeElement || document;
          target.dispatchEvent(new KeyboardEvent('keydown', opts));
          target.dispatchEvent(new KeyboardEvent('keyup', opts));
        })();
    """.trimIndent()
}

internal object CanvasShortcuts {

    /**
     * Shortcuts to hand to the canvas on every platform. The six macOS edit shortcuts
     * (⌘X/C/V/A/Z/⇧Z) are handled separately in [ExcalidrawJcefHost].
     *
     * "Send to back/front" differ by platform, as in Excalidraw: ⌘⌥[ / ⌘⌥] on macOS,
     * Ctrl+Shift+[ / ] elsewhere. Redo is ⌘⇧Z on macOS (handled by the host) and
     * Ctrl+Y / Ctrl+Shift+Z elsewhere.
     */
    fun all(isMac: Boolean): List<CanvasShortcut> {
        val common = listOf(
            CanvasShortcut(KeyEvent.VK_D, "d", "KeyD"),                     // duplicate
            CanvasShortcut(KeyEvent.VK_G, "g", "KeyG"),                     // group
            CanvasShortcut(KeyEvent.VK_G, "G", "KeyG", shift = true),       // ungroup
            CanvasShortcut(KeyEvent.VK_K, "k", "KeyK"),                     // add / edit link
            CanvasShortcut(KeyEvent.VK_F, "f", "KeyF"),                     // search canvas
            CanvasShortcut(KeyEvent.VK_OPEN_BRACKET, "[", "BracketLeft"),   // send backward
            CanvasShortcut(KeyEvent.VK_CLOSE_BRACKET, "]", "BracketRight"), // bring forward
            CanvasShortcut(KeyEvent.VK_C, "c", "KeyC", alt = true),         // copy style
            CanvasShortcut(KeyEvent.VK_V, "v", "KeyV", alt = true),         // paste style
            CanvasShortcut(KeyEvent.VK_C, "C", "KeyC", shift = true),       // copy as PNG
            CanvasShortcut(KeyEvent.VK_E, "E", "KeyE", shift = true),       // export image
            CanvasShortcut(KeyEvent.VK_QUOTE, "'", "Quote"),                // toggle grid
        )
        val platform = if (isMac) {
            listOf(
                CanvasShortcut(KeyEvent.VK_OPEN_BRACKET, "[", "BracketLeft", alt = true),   // send to back
                CanvasShortcut(KeyEvent.VK_CLOSE_BRACKET, "]", "BracketRight", alt = true), // bring to front
            )
        } else {
            listOf(
                CanvasShortcut(KeyEvent.VK_OPEN_BRACKET, "{", "BracketLeft", shift = true),
                CanvasShortcut(KeyEvent.VK_CLOSE_BRACKET, "}", "BracketRight", shift = true),
                CanvasShortcut(KeyEvent.VK_Y, "y", "KeyY"),                  // redo
                CanvasShortcut(KeyEvent.VK_Z, "Z", "KeyZ", shift = true),    // redo
            )
        }
        return common + platform
    }
}
