package com.swaroop.excalidraw.plugin.editor

/**
 * The user's answer when the file changed outside the editor while the canvas had
 * unsaved edits (specs/tla/ExternalChange.tla).
 */
enum class ExternalConflictChoice {
    /** Reload the file into the canvas; the unsaved edits are dropped. */
    LOAD_FROM_DISK,

    /** Keep the canvas and write it now, over the external change. */
    KEEP_MINE
}
