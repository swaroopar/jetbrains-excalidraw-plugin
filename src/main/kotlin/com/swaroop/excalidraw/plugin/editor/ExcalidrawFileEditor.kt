package com.swaroop.excalidraw.plugin.editor

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.ui.jcef.JBCefBrowserBase

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.swaroop.excalidraw.plugin.bridge.ExcalidrawJsBridge
import com.swaroop.excalidraw.plugin.editor.autosave.AlarmScheduler
import com.swaroop.excalidraw.plugin.editor.autosave.AutosaveController
import com.swaroop.excalidraw.plugin.editor.autosave.ManualScheduler
import com.swaroop.excalidraw.plugin.editor.autosave.Scheduler
import com.swaroop.excalidraw.plugin.filetype.ExcalidrawFileMatcher
import com.swaroop.excalidraw.plugin.jcef.ExcalidrawJcefHost
import com.swaroop.excalidraw.plugin.library.LibraryImport
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawLibraryService
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawParseException
import com.swaroop.excalidraw.plugin.persistence.ExcalidrawPersistenceService
import com.swaroop.excalidraw.plugin.persistence.OwnWriteTracker
import com.swaroop.excalidraw.plugin.persistence.ScenePersistence
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.persistence.document.JsonSceneDocument
import com.swaroop.excalidraw.plugin.persistence.document.PngSceneDocument
import com.swaroop.excalidraw.plugin.persistence.document.SceneDocument
import com.swaroop.excalidraw.plugin.persistence.document.SceneLoadResult
import com.swaroop.excalidraw.plugin.persistence.document.SceneSaveResult
import com.swaroop.excalidraw.plugin.theme.ExcalidrawThemeController
import com.swaroop.excalidraw.plugin.util.runOnEdtOrNow
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * ExcalidrawFileEditor: FileEditor implementation for .excalidraw/.excalidraw.png files.
 *
 * Architecture Decisions enforced here:
 *
 *   AD-01 (Persistence-Service): All VirtualFile access goes through
 *   [ExcalidrawPersistenceService.readScene] — never direct byte reads in this class.
 *
 *   AD-02 (No eval): Bridge communication is performed exclusively via
 *   [ExcalidrawJsBridge.loadScene] — no direct JS eval calls.
 *
 *   AD-03 (No source mutation on error): When [ExcalidrawParseException] is caught,
 *   an IDE notification banner is shown via the [notifier] hook. The [VirtualFile] is
 *   never written or deleted. No exception stack-trace is exposed to the UI.
 *
 *   AD-04 (loadEnd-first scene push): The scene is only pushed to the web app after
 *   JCEF fires its [ExcalidrawJcefHost.addLoadEndListener] callback. No premature
 *   scene injection before the DOM is ready.
 *
 *   AD-05 (EDT routing): JCEF callbacks arrive on an internal JCEF thread.
 *   [ApplicationManager.getApplication().invokeLater] re-routes them to the
 *   Event Dispatch Thread before any VFS or UI operation.
 *
 *   AD-3 (Dispose chain): [jcefHost], [bridge], and [ExcalidrawThemeController] are
 *   registered as child-Disposables of this editor via [Disposer.register]. When the
 *   IDE closes the editor, the disposal chain calls their dispose methods automatically,
 *   preventing JCEF resource leaks and LafManagerListener leaks (AC-E4-02, task-05-007).
 *
 * @param project The current IDE [Project] — used for the notification group context.
 *   Null in test mode.
 * @param file The [VirtualFile] being edited. Stored for [getFile] and [readScene].
 * @param jcefHost JCEF browser wrapper. Injected to allow test-mode operation without
 *   a real JBCefBrowser runtime.
 * @param bridge Typed JS-Kotlin bridge. Injected for the same testability reason.
 * @param ownWrites Persistence (read/parse/write) wrapped to mark the editor's own writes.
 * @param notifier Hook called with a human-readable error message when
 *   [ExcalidrawParseException] is caught. In production this fires a real IDE notification
 *   balloon; in test mode it is a lambda the test can inspect (AC-E1-02).
 */
class ExcalidrawFileEditor private constructor(
    private val project: Project?,
    private val file: VirtualFile,
    private val jcefHost: ExcalidrawJcefHost,
    /**
     * The JS-Kotlin bridge for this editor.
     *
     * Exposed as an [internal] property so that [ExportSvgAction] /
     * [ExportPngAction] (same module) can obtain a reference to the bridge
     * without Reflection — required for [ExcalidrawExporter.exportDrawing].
     *
     * Not part of the public [FileEditor] API; do not reference from plugin
     * consumers outside the `com.swaroop.excalidraw.plugin` module.
     */
    internal val bridge: ExcalidrawJsBridge,
    /** All writes go through this, so the VFS listener can tell own saves from external changes. */
    private val ownWrites: OwnWriteTracker,
    /**
     * Owns load/save for this file's on-disk scene format (plain JSON vs
     * scene-embedded PNG) — see [SceneDocument]. Chosen once, in the factory
     * methods below, based on [isExcalidrawPng]; the editor never branches on
     * file format again after that.
     */
    private val document: SceneDocument,
    private val notifier: (String) -> Unit,
    /**
     * Debounce seam for [autosave]'s scheduled writes. Null (production) resolves to
     * an [AlarmScheduler] bound to this editor's lifetime; tests inject a
     * [ManualScheduler] (fired synchronously and deterministically via
     * [ManualScheduler.flush]).
     */
    private val scheduler: Scheduler?,
    /**
     * Optional [ExcalidrawThemeController] bound to this editor's lifecycle.
     *
     * When non-null, [wireLoadEndCallback] calls [ExcalidrawThemeController.pushCurrentTheme]
     * after [ExcalidrawJsBridge.loadScene] — guaranteeing that `window.__excalidrawSetTheme__`
     * is defined before the first theme push (AC-E4-01, task-05-007 timing contract).
     *
     * Registered as a child-Disposable of this editor in the factory methods so the
     * IDE's Disposer chain calls [ExcalidrawThemeController.dispose] when the editor
     * closes (listener-leak-free, AC-E4-02).
     *
     * Null in existing tests that do not exercise theme integration, preserving their
     * [capturedJs] assertions without unexpected `__excalidrawSetTheme__` injections.
     */
    private val themeController: ExcalidrawThemeController?,
    /**
     * Asked (on the EDT) when the file changed outside the editor while the canvas has
     * unsaved edits. A dialog in production; a fixed answer in tests.
     */
    private val externalConflict: () -> ExternalConflictChoice
) : UserDataHolderBase(), FileEditor {

    companion object {
        private val LOG: Logger = Logger.getInstance(ExcalidrawFileEditor::class.java)

        /**
         * True if [events] contain a content change of [file] made outside this editor.
         * The editor's own saves fire their VFS event synchronously while
         * [ownWriteInProgress] is true (see [OwnWriteTracker]).
         */
        /** Production conflict prompt: modal dialog on the EDT. */
        private fun askExternalConflict(project: Project, file: VirtualFile): ExternalConflictChoice {
            val answer = Messages.showYesNoDialog(
                project,
                "'${file.name}' was changed outside the editor, and the drawing has edits " +
                    "that are not saved yet.",
                "File Changed on Disk",
                "Load from Disk",
                "Keep My Drawing",
                Messages.getWarningIcon()
            )
            return if (answer == Messages.YES) {
                ExternalConflictChoice.LOAD_FROM_DISK
            } else {
                ExternalConflictChoice.KEEP_MINE
            }
        }

        internal fun isExternalChange(
            events: List<VFileEvent>,
            file: VirtualFile,
            ownWriteInProgress: Boolean
        ): Boolean =
            !ownWriteInProgress && events.any { it is VFileContentChangeEvent && it.file == file }

        /**
         * Human-readable editor name shown in the IDE tab and "Open with" menu.
         * Stable constant — tests can assert against it without instantiating the class.
         */
        const val EDITOR_NAME: String = "Excalidraw"

        /**
         * Phase 01 stub value for [isModified].
         * Retained for backwards compatibility — real tracking is delegated to [autosave].
         */
        const val IS_MODIFIED_STUB: Boolean = false

        /**
         * Phase 01 stub value for [isValid].
         * Full VFS-lifecycle validation (listen for file deletion/move) comes in a future phase.
         */
        const val IS_VALID_STUB: Boolean = true

        /**
         * Notification group ID used as the group string for [Notifications.Bus.notify].
         * Matches the plugin name for IDE notification categorisation.
         */
        private const val NOTIFICATION_GROUP_ID = "Excalidraw"

        /**
         * Debounce delay in milliseconds for the auto-save alarm (task-04-004, AC-E3-01).
         * After the last [onSceneChanged] call, the editor waits this long before writing
         * the scene to the VFS via [ExcalidrawPersistenceService.writeScene].
         */
        const val AUTOSAVE_DEBOUNCE_MS: Long = 500L

        /**
         * Returns true when [name] identifies a scene-embedded PNG file.
         *
         * Delegates to [ExcalidrawFileMatcher.isExcalidrawPng] — the single owner of
         * the `.excalidraw.png` match rule — rather than hardcoding the suffix here.
         *
         * @param name The file name (not a full path) to test.
         */
        private fun isExcalidrawPng(name: String): Boolean = ExcalidrawFileMatcher.isExcalidrawPng(name)

        /**
         * The single assembly point for [ExcalidrawFileEditor]'s object graph — shared by
         * [invoke] (production) and [createForTest] (unit tests) so the two never drift.
         *
         * Both callers already have a fully-built [bridge] and [jcefHost] in hand; what's
         * left to wire is always the same regardless of which adapters (real JCEF vs stubs)
         * back them:
         *  - construct the editor,
         *  - route [bridge]'s scene-change events to [ExcalidrawFileEditor.onSceneChanged]
         *    via [ExcalidrawJsBridge.registerSceneChangeHandler] — done *after* the editor
         *    exists, which sidesteps the bridge-needs-handler/handler-needs-editor
         *    construction-order cycle without a forward-reference holder,
         *  - register [jcefHost]/[bridge]/[themeController] as child-Disposables,
         *  - wire the loadEnd callback,
         *  - and, in production only ([wireLibraryBrowsing] = true), wire the library
         *    round-trip — chooser/fetch/normalize is owned entirely by [LibraryImport];
         *    this editor only injects [LibraryImport.start]'s result into the canvas.
         */
        private fun assemble(
            project: Project?,
            file: VirtualFile,
            jcefHost: ExcalidrawJcefHost,
            bridge: ExcalidrawJsBridge,
            persistenceService: ScenePersistence,
            notifier: (String) -> Unit,
            scheduler: Scheduler?,
            themeController: ExcalidrawThemeController?,
            wireLibraryBrowsing: Boolean,
            externalConflict: () -> ExternalConflictChoice
        ): ExcalidrawFileEditor {
            val ownWrites = OwnWriteTracker(persistenceService)
            val document: SceneDocument = if (isExcalidrawPng(file.name)) {
                PngSceneDocument(ownWrites)
            } else {
                JsonSceneDocument(ownWrites)
            }

            val editor = ExcalidrawFileEditor(
                project = project,
                file = file,
                jcefHost = jcefHost,
                bridge = bridge,
                ownWrites = ownWrites,
                document = document,
                notifier = notifier,
                scheduler = scheduler,
                themeController = themeController,
                externalConflict = externalConflict
            )

            bridge.registerSceneChangeHandler(editor::onSceneChanged)
            jcefHost.onZoom = { scale, at -> bridge.zoomBy(scale, at.x, at.y) }
            Disposer.register(editor, jcefHost)
            Disposer.register(editor, bridge)
            // Register the ThemeController as a child-Disposable of this editor so the
            // IDE's Disposer chain calls dispose() when the editor closes (listener-leak-free,
            // AC-E4-02, task-05-007).
            themeController?.let { Disposer.register(editor, it) }
            editor.wireLoadEndCallback()
            editor.reloadOnExternalChanges()

            if (wireLibraryBrowsing) {
                // "Browse libraries" → LibraryImport owns the whole round-trip (chooser,
                // fetch, normalize); this editor only injects the result into the canvas.
                project?.let { proj ->
                    jcefHost.onBrowseLibraries = { url ->
                        LibraryImport.start(proj, url) { itemsJson ->
                            if (!editor.isDisposed) bridge.addLibrary(itemsJson)
                        }
                    }
                }
                // Persist the library on every change (IndexedDB is unavailable on the
                // opaque origin), so added libraries survive IDE restarts.
                bridge.registerLibraryChangeCallback { itemsJson ->
                    ExcalidrawLibraryService.getInstance().libraryItemsJson = itemsJson
                }
            }

            return editor
        }

        /**
         * Production constructor — creates real [ExcalidrawJcefHost] and
         * [ExcalidrawJsBridge] instances backed by the live JCEF runtime, then wires them
         * via the shared [assemble] seam.
         *
         * [ExcalidrawJcefHost.browserForBridge] provides the [JBCefBrowser] needed to
         * create the bridge without reflection (scope-extension: ExcalidrawJcefHost.kt
         * gains the internal [browserForBridge] accessor in task-02-007).
         *
         * @param project The IDE project context.
         * @param file The VirtualFile to display.
         */
        operator fun invoke(project: Project, file: VirtualFile): ExcalidrawFileEditor {
            val host = ExcalidrawJcefHost()
            val browser: JBCefBrowserBase = requireNotNull(host.browserForBridge())

            val bridge = ExcalidrawJsBridge.create(browser = browser)

            val notifier: (String) -> Unit = { message ->
                val notification = Notification(
                    NOTIFICATION_GROUP_ID,
                    "Excalidraw: Cannot open file",
                    message,
                    NotificationType.ERROR
                )
                Notifications.Bus.notify(notification, project)
            }

            // Create the ThemeController before assembling the editor so it can be passed
            // as a constructor field (needed by wireLoadEndCallback for the
            // loadEnd-timed pushCurrentTheme call — task-05-007 timing contract).
            val themeController = ExcalidrawThemeController(bridge)

            return assemble(
                project = project,
                file = file,
                jcefHost = host,
                bridge = bridge,
                persistenceService = ExcalidrawPersistenceService(),
                notifier = notifier,
                scheduler = null,
                themeController = themeController,
                wireLibraryBrowsing = true,
                externalConflict = { askExternalConflict(project, file) }
            )
        }

        /**
         * Test factory — creates an editor with pre-built [jcefHost] and [bridge] stubs
         * so that unit tests can run without a live JCEF runtime, wired via the same
         * [assemble] seam [invoke] uses (library browsing excluded — [project] is null in
         * test mode).
         *
         * Callers no longer need to hand-wire [bridge]'s scene-change handler to the
         * editor's [onSceneChanged] themselves (the historical "editorHolder" forward-
         * reference dance): [assemble] does it via
         * [ExcalidrawJsBridge.registerSceneChangeHandler] once the editor exists. Just
         * build [bridge] with whatever `injector`/`readyHandler` a test needs and pass it
         * straight through.
         *
         * The [notifier] parameter lets tests assert that an error notification was
         * triggered (AC-E1-02) without requiring a live IDE notification subsystem.
         *
         * The [scheduler] parameter, when non-null, replaces the real [Alarm]-based
         * debounce with a test-mode [Scheduler] (typically [ManualScheduler], fired
         * synchronously and deterministically via [ManualScheduler.flush]).
         * When null (default), the production [AlarmScheduler] is used.
         *
         * The [themeController] parameter, when non-null, is passed as a constructor field
         * so that [wireLoadEndCallback] can call [ExcalidrawThemeController.pushCurrentTheme]
         * at the correct moment (after loadEnd, when `window.__excalidrawSetTheme__` is
         * defined). The controller is also registered as a child-Disposable of the editor
         * via [Disposer.register] so the lifecycle chain disposes it on editor close
         * (task-05-007, AC-E4-01 timing + AC-E4-02 leak-free).
         *
         * When null (default), no ThemeController is wired — existing tests that assert on
         * [capturedJs] contents are unaffected by unexpected `__excalidrawSetTheme__`
         * injections.
         *
         * A09: not exposed via the IDE plugin.xml extension point — internal test hook only.
         */
        fun createForTest(
            file: VirtualFile,
            jcefHost: ExcalidrawJcefHost,
            bridge: ExcalidrawJsBridge,
            persistenceService: ScenePersistence = ExcalidrawPersistenceService(),
            notifier: (String) -> Unit = { message ->
                LOG.warn("ExcalidrawFileEditor [test-mode] parse error: $message")
            },
            scheduler: Scheduler? = null,
            themeController: ExcalidrawThemeController? = null,
            externalConflict: () -> ExternalConflictChoice = { ExternalConflictChoice.LOAD_FROM_DISK }
        ): ExcalidrawFileEditor = assemble(
            project = null,
            file = file,
            jcefHost = jcefHost,
            bridge = bridge,
            persistenceService = persistenceService,
            notifier = notifier,
            scheduler = scheduler,
            themeController = themeController,
            wireLibraryBrowsing = false,
            externalConflict = externalConflict
        )
    }

    // -------------------------------------------------------------------------
    // Auto-save & scene-change tracking (AD-05)
    // -------------------------------------------------------------------------

    /**
     * Tracks whether the editor has been disposed — checked by the [LibraryImport.start]
     * result callback to avoid touching a disposed bridge. [autosave] tracks its own,
     * separate disposed state for its own callbacks (write results, scheduled runs).
     */
    @Volatile
    private var isDisposed: Boolean = false

    /** Propagates PROP_MODIFIED change events to registered [PropertyChangeListener]s. */
    private val propertyChangeSupport: PropertyChangeSupport = PropertyChangeSupport(this)

    /**
     * Owns the autosave + change-detection state machine (see [AutosaveController]):
     * [currentSceneJson], [isModified], baseline tracking, and the debounced write
     * trigger. [scheduler] is the debounce seam ([AlarmScheduler] bound to this
     * editor's lifetime in production, an injected [ManualScheduler] in tests).
     * [onModifiedChanged] re-fires the exact PROP_MODIFIED event [onSceneChanged] /
     * the old `scheduleAutosave` used to fire separately. [write] delegates the
     * actual persistence to [document] — the controller itself is format-agnostic.
     */
    private val autosave: AutosaveController = AutosaveController(
        scheduler = scheduler ?: AlarmScheduler(this),
        debounceMs = AUTOSAVE_DEBOUNCE_MS,
        onModifiedChanged = { isModifiedNow ->
            propertyChangeSupport.firePropertyChange(FileEditor.getPropModified(), !isModifiedNow, isModifiedNow)
        },
        write = { json, onResult -> document.save(file, json, bridge, onResult) },
        // On close the browser may already be disposed (children dispose first).
        closeWrite = { scene -> document.saveWithoutBrowser(file, scene) }
    )

    /**
     * The most-recently received scene, as canonical JSON ([Scene.toCanonicalJson]). Null
     * until the first [onSceneChanged] call (or, for a format whose load protocol reconciles
     * the canvas up front, until load completes — see [SceneDocument]/[AutosaveController.arm]).
     * Delegates to [autosave]; kept as a `String` here only for external/test convenience —
     * [AutosaveController.currentScene] is the real, structured source of truth.
     */
    val currentSceneJson: String?
        get() = autosave.currentScene?.toCanonicalJson()

    // -------------------------------------------------------------------------
    // Private panel used in test mode (no real JCEF component available)
    // -------------------------------------------------------------------------

    /**
     * Fallback component returned by [getComponent] and [getPreferredFocusedComponent]
     * when the host has no real browser (test mode).
     */
    private val fallbackPanel: JPanel by lazy { JPanel() }

    // -------------------------------------------------------------------------
    // LoadEnd wiring (AD-04, AD-05)
    // -------------------------------------------------------------------------

    /**
     * Registers the scene-push callback on [jcefHost].
     *
     * The callback is invoked on the EDT (AD-05) exactly once after JCEF fires
     * onLoadEnd (AD-04). It delegates the format-specific work (plain JSON vs
     * scene-embedded PNG) entirely to [document] (see [SceneDocument]) and only
     * interprets the sealed [SceneLoadResult] it reports back:
     *  - [SceneLoadResult.LoadedAndBaselined]: [AutosaveController.arm] seeds
     *    [currentSceneJson] and the change-detection baseline immediately (the
     *    format's own round-trip already reconciled the canvas against the file).
     *  - [SceneLoadResult.LoadedAwaitingEcho]: [AutosaveController.awaitEcho] arms
     *    event processing; the canvas's own first `onChange` establishes the
     *    baseline instead (see [onSceneChanged]).
     *  - [SceneLoadResult.Failed]: [notifier] is called (AD-03); no VirtualFile write,
     *    [autosave] is left unarmed. [ExcalidrawThemeController.pushCurrentTheme]
     * and [restorePersistedLibrary] run right after triggering the load, skipped only on
     * a (synchronous) load failure.
     *
     * In test mode (no [ApplicationManager] available), the callback executes
     * synchronously on the caller's thread to keep test assertions deterministic.
     * In production, it is re-routed to the EDT via [ApplicationManager.invokeLater].
     */
    private fun wireLoadEndCallback() {
        jcefHost.addLoadEndListener {
            // AD-05: JCEF fires onLoadEnd on a JCEF-internal thread.
            // Route to EDT via invokeLater before touching VFS or UI.
            runOnEdtOrNow {
                // loadEnd only means "document loaded"; React mounts the app and defines
                // window.__excalidraw*__ asynchronously after that. Wait for the page's
                // ready message before pushing anything (specs/tla/LoadRace.tla). The probe
                // covers a page that became ready before the return channel existed.
                bridge.installReturnChannel()
                bridge.onPageReady {
                    if (!pageLoadStarted) {
                        pageLoadStarted = true
                        loadIntoReadyPage()
                    }
                }
                bridge.installReadyProbe()
            }
        }
    }

    /**
     * Subscribes to VFS changes for this editor's lifetime and reloads the canvas when
     * the file changes outside the IDE (see [onExternalFileChange]). No-op without an
     * Application (unit tests drive [onExternalFileChange] directly).
     */
    private fun reloadOnExternalChanges() {
        val application = ApplicationManager.getApplication() ?: return
        application.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    // after() runs inside the VFS write action; reload outside it.
                    if (isExternalChange(events, file, ownWrites.isWriting)) {
                        application.invokeLater { onExternalFileChange() }
                    }
                }
            }
        )
    }

    /** Set (on the EDT) once the first ready message started the load. */
    private var pageLoadStarted: Boolean = false

    /**
     * Pushes the file's scene (format-specific, via [document]), the theme and the
     * persisted library into the page. Runs once, on the EDT, after the page is ready.
     */
    private fun loadIntoReadyPage() {
        // AD-04/AD-05: [document] owns the format-specific load protocol (plain
        // JSON vs scene-embedded PNG, see SceneDocument); this call may complete
        // synchronously (JSON) or after a bridge round-trip (PNG extraction).
        var failed = false
        document.load(file, bridge) { result -> if (!applyLoadResult(result)) failed = true }
        // AC-E4-01 timing: push the initial theme (and restore the library) right
        // after triggering the load — for a synchronous format this runs after the
        // callback above already fired; for an async format (PNG) it runs before the
        // round-trip completes, matching __excalidrawSetTheme__'s availability once
        // the page has rendered either way. Skipped entirely on a (synchronous) load
        // failure, since nothing was pushed to the canvas to theme.
        if (!failed) {
            themeController?.pushCurrentTheme()
            restorePersistedLibrary()
        }
        // Any other (unexpected) exception propagates to the EDT exception handler
        // and surfaces as an IDE error dialog — intentional (A09: don't swallow unknowns).
    }

    /** Arms [autosave] for a successful load; reports a failed one. Returns false on failure. */
    private fun applyLoadResult(result: SceneLoadResult): Boolean = when (result) {
        is SceneLoadResult.LoadedAndBaselined -> {
            autosave.arm(result.scene)
            true
        }
        SceneLoadResult.LoadedAwaitingEcho -> {
            // The canvas will fire its own render/onChange echo once mounted;
            // that first onSceneChanged call establishes the baseline instead
            // (see the `baseline == null` branch there).
            autosave.awaitEcho()
            true
        }
        is SceneLoadResult.Failed -> {
            // AD-03: invoke the notifier hook, do NOT write VirtualFile.
            // A09: only the human-readable message is surfaced — no stack trace.
            LOG.warn("ExcalidrawFileEditor: load error for '${file.path}': ${result.message}")
            notifier(result.message)
            false
        }
    }

    /**
     * The file changed outside this editor (git checkout/pull, another tool). Without
     * unsaved edits, reload it into the canvas. With unsaved edits, ask the user
     * ([externalConflict]): reload (dropping the pending autosave of the old canvas) or
     * keep the drawing and write it now (specs/tla/ExternalChange.tla). No-op before the
     * page loaded (the first load reads the new content anyway).
     *
     * Called on the EDT by the VFS listener wired in [assemble].
     */
    internal fun onExternalFileChange() {
        if (isDisposed || !pageLoadStarted) return
        if (autosave.isModified && externalConflict() == ExternalConflictChoice.KEEP_MINE) {
            // The user chose their drawing: write it now, over the external change.
            LOG.info("ExcalidrawFileEditor: '${file.path}' changed outside the editor — keeping the drawing")
            autosave.flushNow()
            return
        }
        LOG.info("ExcalidrawFileEditor: '${file.path}' changed outside the editor — reloading")
        autosave.reset()
        document.load(file, bridge) { result -> applyLoadResult(result) }
    }

    // -------------------------------------------------------------------------
    // Library browsing (round-trip: site -> .excalidrawlib -> editor library)
    //
    // The chooser/fetch/normalize round-trip itself lives in LibraryImport; this editor
    // only wires LibraryImport.start's result into ExcalidrawJsBridge.addLibrary (in the
    // production factory) and restores the persisted library on load (below).
    // -------------------------------------------------------------------------

    /**
     * Restores the persisted library into the freshly-loaded editor (called once per
     * load, after the scene + theme are pushed). No-op when nothing has been saved.
     */
    private fun restorePersistedLibrary() {
        // No Application (unit tests) → nothing to restore.
        if (ApplicationManager.getApplication() == null) return
        val saved = try {
            ExcalidrawLibraryService.getInstance().libraryItemsJson
        } catch (_: Throwable) {
            // Service container not available (e.g. lightweight test fixtures) — skip.
            null
        } ?: return
        if (saved == "[]") return
        bridge.loadLibrary(saved)
    }

    // -------------------------------------------------------------------------
    // Scene-change handler (task-03-004, AC-E2-01/E2-02)
    // -------------------------------------------------------------------------

    /**
     * Called when the Excalidraw web app posts a scene-change event over the bridge.
     *
     * Runs on the EDT (the bridge dispatches via `invokeLater`, AD-05). As a defensive
     * measure, this method re-routes to the EDT if called from an unexpected thread.
     *
     * A thin adapter: hands [scene] directly to [AutosaveController.onSceneChanged] — all
     * dirty-tracking, baseline comparison, and debounced-write scheduling lives there now
     * (including PROP_MODIFIED firing, wired once at [autosave]'s construction). No
     * re-serialization happens here: [scene] is already a fully-parsed [Scene], not a raw
     * JSON string, so this boundary is a single Gson hop, not two.
     *
     * A03: [scene] originates from the Excalidraw web app and is already deserialised
     * via Gson at the bridge layer — no raw string concatenation or code execution here.
     */
    fun onSceneChanged(scene: Scene) {
        runOnEdtOrNow { autosave.onSceneChanged(scene) }
    }

    // -------------------------------------------------------------------------
    // FileEditor contract — core methods
    // -------------------------------------------------------------------------

    /**
     * Returns the Swing component that embeds the JCEF browser.
     * Falls back to [fallbackPanel] in test mode (no real browser component).
     */
    override fun getComponent(): JComponent = try {
        jcefHost.component
    } catch (_: IllegalStateException) {
        fallbackPanel
    }

    /**
     * Returns the component that should receive keyboard focus when the editor is activated.
     */
    override fun getPreferredFocusedComponent(): JComponent = try {
        jcefHost.component
    } catch (_: IllegalStateException) {
        fallbackPanel
    }

    /** Human-readable name for this editor type; displayed in the IDE's "Open with" selector. */
    override fun getName(): String = EDITOR_NAME

    /**
     * Re-pushes the current IDE theme whenever this tab becomes the selected editor.
     *
     * Background rationale: [ExcalidrawThemeController] pushes theme updates to every open
     * editor's browser via the live [com.intellij.ide.ui.LafManagerListener] callback (fired
     * on the Application message bus), so in principle all open tabs should update together
     * when the user switches the IDE theme. In practice, background (non-selected) JCEF
     * browser components are not always fully realized/attached to a native peer while
     * hidden, so a theme update delivered while a tab is in the background can be missed or
     * left un-rendered by that tab's Chromium instance. Re-pushing on [selectNotify] (called
     * by the IDE every time this tab becomes visible/active) is a cheap, idempotent
     * belt-and-suspenders fix: it guarantees the visible tab always reflects the current IDE
     * theme the moment the user switches to it, regardless of whether the live push while it
     * was in the background actually landed.
     *
     * Guarded by [ExcalidrawThemeController.isReady]: before the loadEnd callback has
     * fired its own initial [ExcalidrawThemeController.pushCurrentTheme] call, the page
     * has not navigated/rendered yet and `window.__excalidrawSetTheme__` is not defined.
     * Re-pushing at that point is unreliable and was observed to leave freshly-opened
     * tabs stuck showing the wrong (light) theme on first open — regardless of the
     * IDE's actual theme — because `selectNotify` fires as soon as a newly-opened tab
     * becomes active, which is typically well before JCEF's async page load completes.
     * Once [ExcalidrawThemeController.isReady] is true, re-pushing is safe and this is a
     * no-op after disposal (guarded internally by [ExcalidrawThemeController.pushCurrentTheme]).
     *
     * Also calls [ExcalidrawJsBridge.triggerCanvasRefresh]: re-pushing the theme alone is
     * not enough to fix a background tab that already had the correct theme value applied
     * in its JS state (e.g. via the live [com.intellij.ide.ui.LafManagerListener] push while
     * it was hidden) but never got a chance to actually repaint its canvas — React bails
     * out of re-rendering when [ExcalidrawJsBridge.sendThemeUpdate] is called again with an
     * unchanged value, so no new redraw would otherwise be scheduled. Dispatching a
     * synthetic `resize` event forces Excalidraw to redraw its canvas unconditionally.
     */
    override fun selectNotify() {
        themeController?.let { controller ->
            if (controller.isReady) {
                controller.pushCurrentTheme()
                bridge.triggerCanvasRefresh()
            }
        }
    }

    // -------------------------------------------------------------------------
    // FileEditor contract — modification and validity stubs
    // -------------------------------------------------------------------------

    /**
     * Returns true when a scene-change event has been received via [onSceneChanged]
     * since the last save. Returns false initially and after a save clears the flag.
     * Delegates to [AutosaveController.isModified].
     *
     * [IS_MODIFIED_STUB] is retained as a companion constant for backward compatibility.
     */
    override fun isModified(): Boolean = autosave.isModified

    /** Returns true — full VFS-lifecycle checks (file deleted/moved) out of scope here. */
    override fun isValid(): Boolean = IS_VALID_STUB

    // -------------------------------------------------------------------------
    // FileEditor contract — state persistence stubs
    // -------------------------------------------------------------------------

    /** Returns the default [FileEditorState.INSTANCE] (no persistent state). */
    override fun getState(level: FileEditorStateLevel): FileEditorState =
        FileEditorState.INSTANCE

    /** No-op — state persistence out of scope. */
    override fun setState(state: FileEditorState) {
        // no-op
    }

    // -------------------------------------------------------------------------
    // FileEditor contract — property-change listeners (no-ops)
    // -------------------------------------------------------------------------

    /**
     * Registers [listener] for PROP_MODIFIED (and future PROP_VALID) events.
     * Backed by [propertyChangeSupport] — events are fired by [onSceneChanged].
     */
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.addPropertyChangeListener(listener)
    }

    /** Removes a previously registered [PropertyChangeListener]. */
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.removePropertyChangeListener(listener)
    }

    // -------------------------------------------------------------------------
    // FileEditor contract — file accessor
    // -------------------------------------------------------------------------

    /** Returns the [VirtualFile] this editor is displaying. */
    override fun getFile(): VirtualFile = file

    // -------------------------------------------------------------------------
    // Disposable — dispose chain (AD-3)
    // -------------------------------------------------------------------------

    /**
     * Disposes this editor.
     *
     * [jcefHost] and [bridge] are registered as child-Disposables via [Disposer.register],
     * so the IDE's disposal chain calls their [dispose] methods automatically.
     * AD-3: clean dispose chain — no JCEF browser leaks.
     *
     * Auto-save cleanup:
     * - Sets [isDisposed] to guard this editor's own async callbacks (e.g. the library
     *   browser's).
     * - [AutosaveController.dispose] cancels its scheduler (no write after dispose) and
     *   its own callbacks become no-ops.
     */
    override fun dispose() {
        isDisposed = true
        autosave.dispose()
        // Child-Disposable cleanup is handled automatically by the Disposer framework.
    }
}
