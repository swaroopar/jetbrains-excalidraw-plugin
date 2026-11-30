package com.swaroop.excalidraw.plugin.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.swaroop.excalidraw.plugin.filetype.ExcalidrawFileMatcher

/**
 * Application-level persistent service that holds the list of file extensions
 * treated as Excalidraw files.
 *
 * Architecture decisions:
 *   ADR-E7-01: Application-Level PersistentStateComponent — extension list is
 *     IDE-wide, not project-specific.
 *   ADR-E7-02: Normalization (leading dot, lowercase, deduplication) happens here,
 *     not in the UI layer, so programmatic access also gets normalized values.
 *
 * The state is persisted to `excalidraw.xml` via the IntelliJ platform XML
 * serializer (AC-E7-04). No direct file I/O is performed.
 */
@Service(Service.Level.APP)
@State(
    name = "ExcalidrawExtensionSettings",
    storages = [Storage("excalidraw.xml")]
)
class ExcalidrawExtensionSettings : PersistentStateComponent<ExcalidrawExtensionSettings.State> {

    /**
     * Serializable state holder.
     *
     * A plain class (not data class) with a no-arg constructor is required so
     * the IntelliJ XML deserializer can instantiate it reflectively. The default
     * value of [extensions] satisfies AC-E7-02 and is sourced from
     * [ExcalidrawFileMatcher.DEFAULT_EXTENSIONS] — the single owner of the
     * accepted-extension set (see [ExcalidrawFileMatcher] for why).
     */
    class State {
        var extensions: MutableList<String> = ExcalidrawFileMatcher.DEFAULT_EXTENSIONS.toMutableList()

        /**
         * Pixel scale used when saving `.excalidraw.png` files (1x, 2x or 3x).
         * Higher values look sharper on high-DPI screens but make larger files.
         */
        var pngExportScale: Int = DEFAULT_PNG_SCALE
    }

    private var state: State = State()

    // -----------------------------------------------------------------------
    // PersistentStateComponent contract
    // -----------------------------------------------------------------------

    override fun getState(): State = state

    override fun loadState(incoming: State) {
        val normalized = incoming.extensions
            .mapNotNull { normalize(it).ifEmpty { null } }
            .distinct()
        state = State().also {
            it.extensions = normalized.toMutableList()
            it.pngExportScale = clampPngScale(incoming.pngExportScale)
        }
    }

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /**
     * Returns an immutable snapshot of the current extension list (AC-E7-02).
     */
    fun getExtensions(): List<String> = state.extensions.toList()

    /**
     * Adds [ext] to the list after normalization, ignoring duplicates.
     *
     * Empty strings (or strings that become empty after trimming) are silently
     * skipped — not an error, just a no-op.
     */
    fun addExtension(ext: String) {
        val normalized = normalize(ext)
        if (normalized.isEmpty()) return
        if (!state.extensions.contains(normalized)) {
            state.extensions.add(normalized)
        }
    }

    /**
     * Removes the normalized form of [ext] from the list.
     *
     * If the extension is not present the call is a no-op.
     */
    fun removeExtension(ext: String) {
        val normalized = normalize(ext)
        state.extensions.remove(normalized)
    }

    /**
     * Replaces the entire extension list with [list] (after normalizing each entry
     * and removing duplicates).
     */
    fun setExtensions(list: List<String>) {
        val normalized = list
            .mapNotNull { normalize(it).ifEmpty { null } }
            .distinct()
        state.extensions = normalized.toMutableList()
    }

    /** Returns the pixel scale used when saving `.excalidraw.png` files. */
    fun getPngExportScale(): Int = state.pngExportScale

    /** Sets the PNG save scale. Values outside [PNG_SCALES] are clamped into range. */
    fun setPngExportScale(scale: Int) {
        state.pngExportScale = clampPngScale(scale)
    }

    // -----------------------------------------------------------------------
    // Companion
    // -----------------------------------------------------------------------

    companion object {
        /** Default PNG save scale. 1x keeps the original behavior. */
        const val DEFAULT_PNG_SCALE: Int = 1

        /** PNG save scales offered in the settings panel. */
        val PNG_SCALES: List<Int> = listOf(1, 2, 3)

        internal fun clampPngScale(scale: Int): Int =
            scale.coerceIn(PNG_SCALES.first(), PNG_SCALES.last())

        /**
         * Returns the application-level service instance.
         *
         * Returns `null` when no Application context is available (e.g. unit tests
         * that do not bootstrap the IDE platform). Callers must handle the nullable
         * result.
         */
        fun getInstance(): ExcalidrawExtensionSettings? =
            ApplicationManager.getApplication()?.getService(ExcalidrawExtensionSettings::class.java)

        /**
         * Normalizes a file extension:
         * 1. Trim surrounding whitespace.
         * 2. Return empty string for blank input (caller skips it).
         * 3. Ensure a leading dot (e.g. `"png"` → `".png"`).
         * 4. Convert to lowercase.
         *
         * `internal` (ADR-E7-02) so [ExcalidrawSettingsConfigurable], in the same
         * `settings` package, can delegate to this single implementation instead of
         * reimplementing the rule — the UI layer must not have its own copy of the
         * normalization rule, since that would let it silently drift from the
         * persisted-state copy.
         */
        internal fun normalize(ext: String): String {
            val trimmed = ext.trim()
            if (trimmed.isEmpty()) return ""
            val dotted = if (trimmed.startsWith(".")) trimmed else ".$trimmed"
            return dotted.lowercase()
        }
    }
}
