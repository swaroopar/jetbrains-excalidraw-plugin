package com.swaroop.excalidraw.plugin.editor.autosave

import com.intellij.openapi.diagnostic.Logger
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.persistence.document.SceneSaveResult

/**
 * Owns the autosave + change-detection state machine for one open scene: the
 * current [Scene], the dirty/[isModified] flag, the debounced write trigger,
 * and telling a real user edit apart from a no-op `onChange` (theme re-render,
 * selection, scroll, the initial load echo).
 *
 * Format-agnostic by construction — it knows nothing about `.excalidraw` vs
 * `.excalidraw.png`. The caller (`ExcalidrawFileEditor`) tells it when a load has
 * settled via [arm]/[awaitEcho], feeds it scene-change events via [onSceneChanged],
 * and supplies the actual persistence mechanism via the [write] callback (typically
 * `SceneDocument.save`).
 *
 * @param scheduler debounce seam — [AlarmScheduler] in production, [ManualScheduler] in tests.
 * @param debounceMs delay between the last scene change and the write it triggers.
 * @param onModifiedChanged invoked exactly on each false↔true transition of [isModified].
 * @param write persists a [Scene]; reports [SceneSaveResult] back via its callback.
 * @param closeWrite synchronous write used by [dispose] when the editor closes with
 *   unsaved edits — must not need the browser (null: fall back to [write]).
 */
class AutosaveController(
    private val scheduler: Scheduler,
    private val debounceMs: Long,
    private val onModifiedChanged: (Boolean) -> Unit,
    private val write: (scene: Scene, onResult: (SceneSaveResult) -> Unit) -> Unit,
    private val closeWrite: ((Scene) -> Unit)? = null
) {

    companion object {
        private val LOG: Logger = Logger.getInstance(AutosaveController::class.java)
    }

    /** The most-recently received scene. Null until [arm] or the first [onSceneChanged]. */
    @Volatile
    var currentScene: Scene? = null
        private set

    @Volatile
    private var baselineKey: String? = null

    /**
     * Whether the load that produced the current [currentScene] has settled — until this
     * is true, [onSceneChanged] drops events entirely (the canvas may hold stale/unrelated
     * state; see [arm]/[awaitEcho]).
     */
    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var modified: Boolean = false

    @Volatile
    private var disposed: Boolean = false

    /** A debounced write is scheduled and has not run yet. */
    @Volatile
    private var writePending: Boolean = false

    val isModified: Boolean
        get() = modified

    /**
     * The format's load protocol already reconciled the canvas against the file (e.g. a PNG
     * extraction round-trip) — seed [currentScene] and the change-detection baseline from
     * [scene] immediately and arm event processing.
     */
    fun arm(scene: Scene) {
        currentScene = scene
        baselineKey = scene.contentKey()
        ready = true
    }

    /**
     * The format's load has no separate round-trip to consult (e.g. plain JSON) — arm event
     * processing so the canvas's own first `onChange` establishes the baseline instead (see
     * the `baseline == null` branch in [onSceneChanged]).
     */
    fun awaitEcho() {
        ready = true
    }

    /**
     * Feeds a scene-change event. Dropped entirely if not yet [arm]ed/[awaitEcho]d. Otherwise:
     * the first call after arming establishes the baseline (an echo of the load, not an edit);
     * a call whose element content matches the baseline is a no-op re-render; anything else is
     * a genuine edit, which advances the baseline, flips [isModified] to true (firing
     * [onModifiedChanged] on the false→true transition), and (re)schedules a debounced write.
     */
    fun onSceneChanged(scene: Scene) {
        if (!ready) {
            LOG.debug("onSceneChanged ignored: controller not yet armed")
            return
        }
        currentScene = scene
        val newKey = scene.contentKey()
        val baseline = baselineKey
        when {
            baseline == null -> baselineKey = newKey
            newKey == baseline -> { /* no meaningful content change */ }
            else -> {
                baselineKey = newKey
                setModified(true)
                scheduleWrite()
            }
        }
    }

    /** Runs a pending debounced write now instead of waiting for the debounce. */
    fun flushNow() {
        if (disposed || !writePending) return
        scheduler.cancel()
        runWrite()
    }

    /**
     * Forgets the loaded scene before the file is reloaded into the canvas: drops a
     * pending write (the stale canvas must not overwrite the new file content), clears
     * the baseline and the modified flag, and stops processing events until the reload
     * arms the controller again via [arm]/[awaitEcho] (specs/tla/ExternalChange.tla).
     */
    fun reset() {
        scheduler.cancel()
        writePending = false
        ready = false
        currentScene = null
        baselineKey = null
        setModified(false)
    }

    /**
     * Writes unsaved edits immediately (so closing the editor within the debounce window,
     * or while an async save is still in flight, does not lose the last edit), then
     * cancels the scheduler; further [onSceneChanged]/writes become no-ops. Idempotent.
     *
     * Uses [closeWrite] when given: by the time the editor is disposed the browser that
     * an async (PNG) save needs may already be gone (specs/tla/CloseFlush.tla).
     */
    fun dispose() {
        if (disposed) return
        scheduler.cancel()
        val unsaved = writePending || modified
        val scene = currentScene
        val close = closeWrite
        when {
            !unsaved || scene == null -> Unit
            close != null -> close(scene)
            writePending -> runWrite()
        }
        writePending = false
        disposed = true
    }

    private fun scheduleWrite() {
        writePending = true
        scheduler.schedule(debounceMs) {
            if (disposed) return@schedule
            runWrite()
        }
    }

    private fun runWrite() {
        writePending = false
        val scene = currentScene ?: return
        val writtenKey = scene.contentKey()
        write(scene) { result ->
            if (disposed) return@write
            when (result) {
                // Only clear the flag if no newer edit arrived while an async save
                // (PNG re-export) was in flight (specs/tla/PngAutosave.tla, ModifiedHonest).
                SceneSaveResult.Saved -> if (writtenKey == baselineKey) setModified(false)
                is SceneSaveResult.Failed ->
                    LOG.warn("AutosaveController: save failed: ${result.message}")
                SceneSaveResult.Skipped -> { /* expected, silent no-op */ }
            }
        }
    }

    private fun setModified(value: Boolean) {
        if (modified != value) {
            modified = value
            onModifiedChanged(value)
        }
    }
}
