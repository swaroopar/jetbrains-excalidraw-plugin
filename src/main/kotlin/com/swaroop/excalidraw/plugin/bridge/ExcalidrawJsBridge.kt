package com.swaroop.excalidraw.plugin.bridge

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefJSQuery
import com.swaroop.excalidraw.plugin.export.ExportMessage
import com.swaroop.excalidraw.plugin.persistence.Scene
import com.swaroop.excalidraw.plugin.util.runOnEdtOrNow

/**
 * ExcalidrawJsBridge — typed bidirectional channel between Kotlin and the
 * Excalidraw web app running in JCEF.
 *
 * Architecture decisions enforced here:
 *
 *   AD-02 (No eval without handler): All Kotlin→JS communication is done via a
 *   single, named window function (`window.__excalidrawLoadScene__`). The function
 *   is called with a single JSON string argument produced by
 *   [BridgeMessage.LoadScene.toJson]. The JSON string is embedded in the JS call
 *   as a properly escaped string literal — no raw [eval] is used.
 *
 *   A03 (Injection prevention): The JSON payload is serialised by [Gson] and then
 *   the resulting string is escaped by [Gson.toJson] *again* to produce a safe
 *   JS string literal — no runtime string concatenation of untrusted data.
 *
 *   Disposal: The bridge implements [Disposable]. After [dispose] is called,
 *   [loadScene] is a no-op and [simulateSceneChange] is a no-op. In production
 *   mode, the [JBCefJSQuery] is also disposed so that the message router handler
 *   is removed.
 *
 * Threading: [loadScene] may be called on the EDT; it delegates the actual
 * browser call to [injector] which, in production, calls
 * `CefBrowser.executeJavaScript` (thread-safe).
 *
 * Scene-change back-channel (task-03-003):
 *   Incoming JS→Kotlin JSON payloads are untrusted. They are deserialised
 *   exclusively via [BridgeMessage.fromJson] (Gson-typed, no eval). Malformed or
 *   unknown payloads are logged at WARN level and silently discarded — no crash,
 *   no silent swallow without log.
 */
class ExcalidrawJsBridge private constructor(
    private val injector: (String) -> Unit,
    private val readyHandler: (String) -> Unit,
    private val jsQueryDispose: (() -> Unit)?,
    sceneChangeHandler: (Scene) -> Unit = {},
    /**
     * Produces the JS expression that sends a payload string to the Kotlin
     * [JBCefJSQuery] handler.  In production this is [JBCefJSQuery.inject];
     * in test mode it is a no-op stub (the return channel is never exercised
     * via real JCEF in unit tests — [simulateSceneChange] is used instead).
     *
     * The lambda receives a JS identifier name (a local variable that holds
     * the payload at call time) and returns a JS expression string.
     *
     * A03: the expression is produced by [JBCefJSQuery.inject], not by
     * string-concatenating user/file data.  The payload identifier is a safe
     * JS variable reference, not untrusted content.
     */
    private val jsQueryInject: (String) -> String = { "" },
    /**
     * Produces the JS expression that performs a request/response round-trip to the
     * clipboard [JBCefJSQuery] (see [installClipboardBridge]). Unlike [jsQueryInject]
     * (fire-and-forget), this uses the three-arg [JBCefJSQuery.inject] so the JS side
     * receives the system-clipboard text back via an onSuccess callback.
     *
     * The lambda receives the JS identifiers holding the request payload and the
     * success/failure callbacks, and returns the native query-call expression.
     * In test mode it is a no-op stub.
     */
    private val clipboardInject: (reqVar: String, okVar: String, errVar: String) -> String = { _, _, _ -> "" },
    /** Fires export/PNG request timeouts (see [SerialRequestChannel]). */
    timeouts: TimeoutScheduler = TimeoutScheduler.NEVER
) : Disposable {

    @Volatile
    private var disposed: Boolean = false

    /**
     * Backs [sceneChangeHandler] as a mutable slot so [registerSceneChangeHandler] can
     * overwrite the constructor default after construction — see that method for why.
     */
    @Volatile
    private var sceneChangeHandler: (Scene) -> Unit = sceneChangeHandler

    /**
     * Export requests (JS→Kotlin results, task-06-004). One in flight at a time, the rest
     * queued: results carry no request id, so this is what pairs each result with its
     * caller (specs/tla/ExportSlot.tla). Fed by [exportCanvas].
     */
    private val exportResultChannel = SerialRequestChannel(timeouts, REQUEST_TIMEOUT_MS) {
        ExportMessage.ExportResult(format = "", data = "", error = "export timed out (no answer from the page)")
    }

    /**
     * One-shot callback slot for PNG extraction results (JS→Kotlin, task-07-003). Set by
     * [registerPngExtractedCallback]; delivered exactly once via [OneShotCallback.deliver].
     */
    private val pngExtractedCallback = OneShotCallback<BridgeMessage.PngExtracted>()

    /**
     * One-shot callback for the page's `sceneLoaded` ack of [loadScene]
     * (specs/tla/LoadRace.tla).
     */
    private val sceneLoadedCallback = OneShotCallback<Unit>()

    /**
     * PNG re-embedding requests (JS→Kotlin results, task-07-003). One in flight at a time,
     * the rest queued, so each result reaches its own caller in request order
     * (specs/tla/PngAutosave.tla). Fed by [exportPngScene].
     */
    private val pngExportedChannel = SerialRequestChannel(timeouts, REQUEST_TIMEOUT_MS) {
        BridgeMessage.PngExported(base64Png = null, error = "PNG export timed out (no answer from the page)")
    }

    /**
     * Invoked (on the EDT) whenever the web app reports it is ready — see [onPageReady].
     */
    @Volatile
    private var pageReadyCallback: (() -> Unit)? = null

    /**
     * Persistent (not one-shot) callback for library changes (JS→Kotlin). Set by
     * [registerLibraryChangeCallback]; invoked on every [BridgeMessage.LibraryChange]
     * with the full library items JSON so the host can persist it.
     */
    @Volatile
    internal var libraryChangeCallback: ((String) -> Unit)? = null

    /**
     * Serialises [scene] via [BridgeMessage.LoadScene.toJson] and injects a JS
     * call to `window.__excalidrawLoadScene__` with the resulting JSON as a
     * string literal argument.
     *
     * A03 compliance:
     * - [BridgeMessage.LoadScene.toJson] produces a sanitised JSON string.
     * - [GSON.toJson] encodes that string into an escaped JS string literal
     *   (adds surrounding double-quotes and escapes internal quotes/backslashes).
     * - No `eval()`, no `Function(code)`, no template-literal injection.
     * - The JS fragment is therefore of the form:
     *     `window.__excalidrawLoadScene__("{\"type\":\"loadScene\",...}")`
     *   where the inner payload is a pure JSON string with no executable code.
     *
     * [onApplied] (if given) runs on the EDT once the page acks with `sceneLoaded`,
     * i.e. the scene is really on the canvas.
     */
    fun loadScene(scene: Scene, onApplied: (() -> Unit)? = null) {
        if (disposed) return
        if (onApplied != null) sceneLoadedCallback.set { onApplied() }
        val json = BridgeMessage.LoadScene(scene).toJson()
        callJsFunction(LOAD_SCENE_FN, json)
    }

    /**
     * Injects a JS call to `window.__excalidrawSetTheme__` with the theme string
     * encoded as a safe JS string literal via [Gson.toJson].
     *
     * A03 compliance:
     * - [theme] is encoded via [GSON.toJson] to produce a properly escaped
     *   double-quoted JS string literal — no raw string concatenation of
     *   user-controlled data, no eval().
     * - The call is of the form:
     *     `window.__excalidrawSetTheme__("dark");`
     *   where the argument is a pure JSON string literal.
     *
     * After [dispose] this is a no-op.
     *
     * @param theme The Excalidraw theme value — expected to be "dark" or "light".
     */
    fun sendThemeUpdate(theme: String) {
        callJsFunction(THEME_FN, theme)
    }

    /**
     * Forces the Excalidraw canvas to repaint by dispatching a synthetic `resize`
     * event on `window`.
     *
     * Rationale: JCEF's embedded Chromium instance follows the OS's native
     * occlusion/visibility notifications (macOS `NSView` occlusion, etc.) to save
     * CPU — while a tab's browser view is covered by another (non-selected editor
     * tab), Chromium throttles/suspends `requestAnimationFrame`-driven rendering.
     * A React state update delivered while occluded (e.g. a live IDE theme-switch
     * push to a background tab) can update the page's JS state correctly without
     * ever producing a visible repaint, and — because the underlying
     * `requestAnimationFrame` redraw this triggers is silently dropped rather than
     * merely deferred — simply making the tab visible again does not reliably
     * repaint it. Re-sending the *same* theme value once visible again
     * (see [selectNotify][com.swaroop.excalidraw.plugin.editor.ExcalidrawFileEditor.selectNotify])
     * is also insufficient on its own: React bails out of re-rendering when
     * `setState` receives an unchanged value, so no new redraw gets scheduled.
     *
     * A synthetic `resize` event is a robust, library-agnostic way to force a
     * canvas-based app to redraw regardless of any of the above — Excalidraw
     * already listens for `resize` to keep the canvas in sync with its container,
     * so dispatching one on demand reuses that existing, well-tested code path
     * instead of reaching into Excalidraw-internal render APIs.
     *
     * After [dispose] this is a no-op.
     */
    fun triggerCanvasRefresh() {
        if (disposed) return
        injector("window.dispatchEvent(new Event('resize'));")
    }

    /**
     * Injects a JS call to `window.__excalidrawZoomBy__` to zoom the canvas by the
     * multiplicative [scale] around the point ([x], [y]) in the browser's coordinate space.
     *
     * A03: [scale], [x], [y] are plain numeric primitives — no untrusted data, no eval.
     * After [dispose] this is a no-op.
     */
    fun zoomBy(scale: Double, x: Int, y: Int) {
        callJsFunction(ZOOM_FN, scale, x, y)
    }

    /**
     * Injects a JS call to `window.__excalidrawAddLibrary__` with a JSON array of
     * Excalidraw library items (parsed/normalised by the Kotlin side from a fetched
     * `.excalidrawlib`). The JS side merges them via excalidrawAPI.updateLibrary.
     *
     * A03: [libraryItemsJson] is passed only as a quoted JS string literal (via Gson) —
     * no eval, no concatenation. After [dispose] this is a no-op.
     */
    fun addLibrary(libraryItemsJson: String) {
        callJsFunction(ADD_LIBRARY_FN, libraryItemsJson)
    }

    /**
     * Injects a JS call to `window.__excalidrawLoadLibrary__` to REPLACE the editor's
     * library with [libraryItemsJson] (a JSON array of library items). Used at load time
     * to restore the persisted library. A03: passed only as a quoted JS string literal.
     * After [dispose] this is a no-op.
     */
    fun loadLibrary(libraryItemsJson: String) {
        callJsFunction(LOAD_LIBRARY_FN, libraryItemsJson)
    }

    /**
     * Registers a persistent callback invoked with the full library items JSON whenever
     * the editor's library changes (add/remove/reorder). Used by the editor to persist
     * the library. After [dispose] this is a no-op.
     */
    fun registerLibraryChangeCallback(cb: (String) -> Unit) {
        if (disposed) return
        libraryChangeCallback = cb
    }

    /**
     * Overwrites the scene-change handler after construction.
     *
     * [com.swaroop.excalidraw.plugin.editor.ExcalidrawFileEditor]'s single wiring seam
     * ([ExcalidrawFileEditor.assemble]) calls this once, right after building the editor
     * instance from this bridge, to route [BridgeMessage.SceneChange] events to
     * [ExcalidrawFileEditor.onSceneChanged] — without it, constructing the bridge (which
     * needs the handler) and the editor (which needs the bridge) would be circular, forcing
     * every caller to hand-roll a forward-reference workaround. After [dispose] this is a
     * no-op.
     */
    fun registerSceneChangeHandler(handler: (Scene) -> Unit) {
        if (disposed) return
        sceneChangeHandler = handler
    }

    /**
     * Encodes arguments and injects a safe JS call to a named window function.
     *
     * A03 compliance: numeric arguments are embedded directly; all other arguments
     * are encoded via [GSON.toJson] to produce properly escaped JS string literals.
     * No eval, no runtime string concatenation of untrusted data — the call is
     * safe by construction.
     *
     * The generated call is of the form:
     *     `window.$name(arg1, "arg2", 3.0, ...);`
     *
     * where string/object arguments are JSON-encoded and numeric arguments pass through.
     *
     * After [dispose] this is a no-op.
     *
     * @param name The stable window function name (must be a valid JS identifier).
     * @param args Arguments to pass to the function: numeric types (Int, Double, etc.)
     *   are embedded directly; all other types are JSON-encoded via [GSON.toJson].
     */
    private fun callJsFunction(name: String, vararg args: Any) {
        if (disposed) return
        val encodedArgs = args.joinToString(", ") { arg ->
            when (arg) {
                is Number -> arg.toString()
                else -> GSON.toJson(arg)
            }
        }
        val jsCall = "window.$name($encodedArgs);"
        injector(jsCall)
    }

    /**
     * Exports the live canvas and delivers the result to [cb] (on the EDT).
     *
     * Requests are serialized: if another export is in flight, this one is queued and
     * its JS call is only injected once the previous result arrived. The web app's
     * `exportResult` message carries no request id, so this is what guarantees each
     * result reaches the caller that asked for it (specs/tla/ExportSlot.tla).
     *
     * After [dispose] this is a no-op.
     */
    fun exportCanvas(format: String, scale: Double, cb: (ExportMessage.ExportResult) -> Unit) {
        if (disposed) return
        exportResultChannel.submit(cb) { id -> requestExport(format, scale, id) }
    }

    /**
     * Injects a JS call to `window.__excalidrawExport__` that triggers an export
     * in the Excalidraw web app.
     *
     * A03 compliance:
     * - [format] is encoded via [GSON.toJson] to produce a properly escaped
     *   double-quoted JS string literal — no raw string concatenation of
     *   user-controlled data.
     * - [scale] is a [Double] (a numeric primitive) — safe for direct embedding.
     * - No [eval], no [Function] constructor, no template-literal injection.
     * - The call is of the form:
     *     `window.__excalidrawExport__("svg", 1.0);`
     *
     * After [dispose] this is a no-op.
     *
     * @param format The export format — expected to be `"svg"` or `"png"`.
     * @param scale  The device-pixel scale factor for PNG exports.
     */
    private fun requestExport(format: String, scale: Double, requestId: Long) {
        callJsFunction(EXPORT_FN, format, scale, requestId)
    }

    /**
     * Registers a one-shot callback for the next JS→Kotlin PNG extraction result.
     *
     * The [cb] is stored in the [pngExtractedCallback] slot. When the web app posts
     * a pngExtracted message (via [simulatePngExtracted] in tests or the real
     * [JBCefJSQuery] handler in production), the callback is invoked on the EDT via
     * [ApplicationManager.getApplication().invokeLater] and then the slot is cleared
     * to null — guaranteeing at-most-once delivery.
     *
     * After [dispose] this is a no-op.
     *
     * @param cb Lambda invoked with the [BridgeMessage.PngExtracted] payload.
     */
    fun registerPngExtractedCallback(cb: (BridgeMessage.PngExtracted) -> Unit) {
        if (disposed) return
        pngExtractedCallback.set(cb)
    }

    /**
     * Renders [sceneJson] to a scene-embedded PNG at [scale] and delivers the result
     * to [cb] (on the EDT).
     *
     * Requests are serialized like [exportCanvas]: one render in flight, the rest
     * queued, so results can neither be dropped nor applied out of order
     * (specs/tla/PngAutosave.tla).
     *
     * After [dispose] this is a no-op.
     */
    fun exportPngScene(sceneJson: String, scale: Int, cb: (BridgeMessage.PngExported) -> Unit) {
        if (disposed) return
        pngExportedChannel.submit(cb) { id -> requestPngExport(sceneJson, scale, id) }
    }

    /**
     * Injects a JS call to `window.__excalidrawLoadPng__` that triggers PNG
     * scene extraction in the Excalidraw web app.
     *
     * A03 compliance:
     * - [dataUrl] is encoded via [GSON.toJson] to produce a properly escaped
     *   double-quoted JS string literal — no raw string concatenation of
     *   user-controlled data, no eval().
     * - The call is of the form:
     *     `window.__excalidrawLoadPng__("data:image/png;base64,...");`
     *
     * After [dispose] this is a no-op.
     *
     * @param dataUrl The data URL of the PNG file to extract the scene from.
     */
    fun requestPngExtract(dataUrl: String) {
        callJsFunction(LOAD_PNG_FN, dataUrl)
    }

    /**
     * Injects a JS call to `window.__excalidrawExportPng__` that triggers PNG
     * re-embedding in the Excalidraw web app.
     *
     * A03 compliance:
     * - [sceneJson] is encoded via [GSON.toJson] to produce a properly escaped
     *   double-quoted JS string literal — no raw string concatenation of
     *   user-controlled data, no eval().
     * - The call is of the form:
     *     `window.__excalidrawExportPng__("{\"type\":\"excalidraw\",...}");`
     *
     * After [dispose] this is a no-op.
     *
     * @param sceneJson The Excalidraw scene JSON to embed in the PNG.
     * @param scale     Pixel scale of the rendered PNG (1 = original size).
     */
    private fun requestPngExport(sceneJson: String, scale: Int, requestId: Long) {
        callJsFunction(EXPORT_PNG_FN, sceneJson, scale, requestId)
    }

    /**
     * Sets [cb] to run (on the EDT) when the web app reports it is ready, i.e. React has
     * mounted and the `window.__excalidraw*__` functions exist. JCEF's loadEnd does not
     * guarantee that (specs/tla/LoadRace.tla). The page may report more than once
     * (see [installReadyProbe]); callers must tolerate repeats.
     *
     * After [dispose] this is a no-op.
     */
    fun onPageReady(cb: () -> Unit) {
        if (disposed) return
        pageReadyCallback = cb
    }

    /**
     * Asks a page that became ready before [installReturnChannel] ran (so its own ready
     * message was lost) to report again. Call right after [installReturnChannel].
     *
     * After [dispose] this is a no-op.
     */
    fun installReadyProbe() {
        if (disposed) return
        injector(
            "if (window.$PAGE_READY_FLAG === true && typeof window.$RETURN_CHANNEL_FN === \"function\") " +
                "{ window.$RETURN_CHANNEL_FN(JSON.stringify({ type: \"ready\" })); }"
        )
    }

    /**
     * Installs the JS→Kotlin return channel in the loaded page by injecting a
     * JS script that defines `window.__excalidrawPostToKotlin__`.
     *
     * The installed function is the stable, named counterpart of
     * `window.__excalidrawLoadScene__` (the Kotlin→JS channel):
     *
     * ```js
     * window.__excalidrawPostToKotlin__ = function(payload) {
     *   <jsQuery.inject(payload)>
     * };
     * ```
     *
     * where `<jsQuery.inject(payload)>` is the expression produced by
     * [JBCefJSQuery.inject] — a safe JCEF native query call that routes
     * `payload` to the registered [addHandler] on the Kotlin side.
     *
     * A03 compliance:
     * - The payload argument is a JS variable reference, not concatenated
     *   user data.  No `eval()`, no `Function(code)`.
     * - [jsQueryInject] is [JBCefJSQuery.inject] in production — it builds
     *   the native `window.cefQuery_*` call internally; we do not replicate
     *   that logic here.
     *
     * Must be called after the page has loaded (i.e. from the loadEnd
     * callback) so that the injected function is available before the first
     * [onChange] event fires from the Excalidraw React component.
     *
     * After [dispose] this is a no-op.
     */
    fun installReturnChannel() {
        if (disposed) return
        // jsQueryInject("p") produces the JBCefJSQuery native call expression
        // that sends the value of the JS variable `p` to Kotlin's addHandler.
        // We wrap it in a named window function so the JS bundle can call it
        // via the stable name __excalidrawPostToKotlin__.
        val injectExpr = jsQueryInject("p")
        val js = "window.__excalidrawPostToKotlin__ = function(p) { $injectExpr };"
        injector(js)
    }

    /**
     * Installs a clipboard bridge in the loaded page: routes the browser's async
     * Clipboard API through the JVM system clipboard.
     *
     * Why this is needed: Excalidraw copy/paste uses `navigator.clipboard.readText()`
     * / `writeText()` (and `read()`/`write()`). In embedded Chromium (JCEF) the async
     * clipboard READ is gated behind a `clipboard-read` permission that has no UI and is
     * auto-denied, so pasting fails with Excalidraw's "Couldn't paste (couldn't read from
     * system clipboard)". JCEF exposes no permission-prompt hook to grant it. Instead we
     * replace `navigator.clipboard` with a shim whose `readText`/`writeText`/`read`/`write`
     * round-trip to Kotlin via a [JBCefJSQuery], and Kotlin reads/writes the real OS
     * clipboard (see [readSystemClipboardText] / [writeSystemClipboardText]).
     *
     * `read()` returns the clipboard text wrapped as a `text/plain` `ClipboardItem`, and
     * `write()` bridges the `text/plain` item — matching Excalidraw's element/text copy &
     * paste (its serialised elements travel as `text/plain` JSON). Image (PNG) clipboard
     * items are out of scope here and fall through to a no-op.
     *
     * Injected once per load (guarded by `__excalidrawClipboardInstalled__`), from the
     * loadEnd callback like [installReturnChannel]; Excalidraw re-reads `navigator.clipboard`
     * on every call, so replacing it after mount takes effect for all later copy/paste.
     *
     * A03: the request payload is a JSON string; the injected code contains no eval / no
     * concatenation of untrusted data — only the fixed shim and the [JBCefJSQuery] call.
     * After [dispose] this is a no-op.
     */
    fun installClipboardBridge() {
        if (disposed) return
        // The three-arg inject wires request → onSuccess(text) / onFailure(code,msg).
        val queryCall = clipboardInject("requestJson", "onOk", "onErr")
        val js = """
            (function () {
              if (window.__excalidrawClipboardInstalled__) { return; }
              window.__excalidrawClipboardInstalled__ = true;
              window.$CLIPBOARD_FN = function (requestJson, onOk, onErr) { $queryCall };
              function bridge(reqObj) {
                return new Promise(function (resolve, reject) {
                  if (typeof window.$CLIPBOARD_FN !== "function") { reject(new Error("clipboard bridge unavailable")); return; }
                  window.$CLIPBOARD_FN(JSON.stringify(reqObj),
                    function (resp) { resolve(typeof resp === "string" ? resp : ""); },
                    function (code, msg) { reject(new Error(msg || "clipboard bridge error")); });
                });
              }
              var shim = {
                readText: function () { return bridge({ op: "readText" }); },
                writeText: function (text) { return bridge({ op: "writeText", text: (text == null ? "" : String(text)) }).then(function () { return undefined; }); },
                read: function () {
                  return bridge({ op: "readText" }).then(function (text) {
                    if (!text) { return []; }
                    return [new window.ClipboardItem({ "text/plain": new Blob([text], { type: "text/plain" }) })];
                  });
                },
                write: function (items) {
                  try {
                    if (items && items.length) {
                      var item = items[0];
                      if (item && item.types && item.types.indexOf("text/plain") !== -1 && typeof item.getType === "function") {
                        return item.getType("text/plain")
                          .then(function (b) { return b.text(); })
                          .then(function (t) { return bridge({ op: "writeText", text: String(t) }); })
                          .then(function () { return undefined; });
                      }
                    }
                  } catch (e) { /* fall through to no-op */ }
                  return Promise.resolve();
                }
              };
              try {
                Object.defineProperty(navigator, "clipboard", { value: shim, configurable: true });
              } catch (e) {
                try {
                  navigator.clipboard.readText = shim.readText;
                  navigator.clipboard.writeText = shim.writeText;
                  navigator.clipboard.read = shim.read;
                  navigator.clipboard.write = shim.write;
                } catch (e2) { /* clipboard not patchable — leave native (paste stays broken) */ }
              }
            })();
        """.trimIndent()
        injector(js)
    }

    /**
     * Invokes [readyHandler] with [signal].  Called in production by the
     * [JBCefJSQuery] message-router handler when the JS side calls the query
     * function.  Exposed internally so that unit tests can simulate the signal
     * without a real JCEF runtime.
     *
     * Test-only: do not call from production code paths.
     */
    internal fun simulateReadySignal(signal: String) {
        readyHandler(signal)
    }

    /** Simulates the web app's `{"type":"sceneLoaded"}` ack of [loadScene] (test-only). */
    internal fun simulateSceneLoaded() {
        if (disposed) return
        dispatch("""{"type":"sceneLoaded"}""", BridgeMessage.SceneLoaded)
    }

    /** Simulates the web app's `{"type":"ready"}` message (test-only). */
    internal fun simulatePageReady() {
        if (disposed) return
        dispatch("""{"type":"ready"}""", BridgeMessage.Ready)
    }

    /**
     * Simulates receiving a JS→Kotlin message from the Excalidraw app (test-only).
     * Parses [json] and routes it through [dispatch] (same routing as production).
     *
     * After [dispose], this is a no-op.
     *
     * Security (A09): malformed or unknown payloads are logged at WARN level.
     * No crash, no silent swallow.
     *
     * Test-only: do not call from production code paths (production wires the
     * JBCefJSQuery handler instead).
     */
    internal fun simulateSceneChange(json: String) {
        if (disposed) return
        val message = BridgeMessage.fromJson(json)
        dispatch(json, message)
    }

    /**
     * Simulates receiving an export result from the Excalidraw app (test-only).
     * Parses [json] and routes it through [dispatch] (same routing as production).
     *
     * After [dispose], this is a no-op.
     *
     * Security (A09): malformed or unknown payloads are logged at WARN level.
     * No crash, no silent swallow.
     *
     * Test-only: do not call from production code paths (production wires the
     * [JBCefJSQuery] handler instead).
     */
    internal fun simulateExportResult(json: String) {
        if (disposed) return
        val message = BridgeMessage.fromJson(json)
        dispatch(json, message)
    }

    /**
     * Simulates receiving a PNG extraction result from the Excalidraw app (test-only).
     * Parses [json] and routes it through [dispatch] (same routing as production).
     *
     * After [dispose], this is a no-op.
     *
     * Security (A09): malformed or unknown payloads are logged at WARN level.
     * No crash, no silent swallow.
     *
     * Test-only: do not call from production code paths.
     */
    internal fun simulatePngExtracted(json: String) {
        if (disposed) return
        val message = BridgeMessage.fromJson(json)
        dispatch(json, message)
    }

    /**
     * Simulates receiving a PNG export result from the Excalidraw app (test-only).
     * Parses [json] and routes it through [dispatch] (same routing as production).
     *
     * After [dispose], this is a no-op.
     *
     * Security (A09): malformed or unknown payloads are logged at WARN level.
     * No crash, no silent swallow.
     *
     * Test-only: do not call from production code paths.
     */
    internal fun simulatePngExported(json: String) {
        if (disposed) return
        val message = BridgeMessage.fromJson(json)
        dispatch(json, message)
    }

    /**
     * Disposes the bridge: marks it as disposed and releases the [JBCefJSQuery]
     * (if in production mode) so that the message router handler is cleaned up.
     * After disposal, [loadScene] and [simulateSceneChange] are no-ops.
     */
    override fun dispose() {
        disposed = true
        exportResultChannel.clear()
        pngExtractedCallback.clear()
        pngExportedChannel.clear()
        sceneLoadedCallback.clear()
        jsQueryDispose?.invoke()
    }

    /**
     * Dispatches a parsed JS→Kotlin message to its handler based on type.
     * Centralizes all message routing logic so production and test paths
     * use identical dispatch behavior.
     *
     * Routes via [BridgeMessage] type:
     * - [BridgeMessage.SceneChange] → [sceneChangeHandler] on EDT
     * - [BridgeMessage.ExportResult] → [exportResultCallback]
     * - [BridgeMessage.PngExtracted] → [pngExtractedCallback]
     * - [BridgeMessage.PngExported] → [pngExportedCallback]
     * - [BridgeMessage.LibraryChange] → [libraryChangeCallback] on EDT
     * - [BridgeMessage.Ready] or null → [readyHandler] with raw JSON
     *
     * Malformed (null) payloads are logged at WARN level.
     *
     * @param rawJson The original JSON string (used to pass to [readyHandler]
     *   for backwards compatibility with the single-handler design).
     * @param parsed The [BridgeMessage] parsed from [rawJson], or null if
     *   malformed or unrecognised.
     */
    private fun dispatch(rawJson: String, parsed: BridgeMessage?) {
        when (parsed) {
            is BridgeMessage.SceneChange -> {
                runOnEdtOrNow { sceneChangeHandler(parsed.payload) }
            }
            is BridgeMessage.ExportResult -> {
                exportResultChannel.deliver(parsed.payload.requestId, parsed.payload)
            }
            is BridgeMessage.PngExtracted -> {
                pngExtractedCallback.deliver(parsed)
            }
            is BridgeMessage.PngExported -> {
                pngExportedChannel.deliver(parsed.requestId, parsed)
            }
            is BridgeMessage.LibraryChange -> {
                val cb = libraryChangeCallback
                if (cb != null) {
                    runOnEdtOrNow { cb(parsed.libraryItemsJson) }
                }
            }
            is BridgeMessage.SceneLoaded -> sceneLoadedCallback.deliver(Unit)
            is BridgeMessage.Ready -> {
                pageReadyCallback?.let { cb -> runOnEdtOrNow { cb() } }
                readyHandler(rawJson)
            }
            null -> {
                readyHandler(rawJson)
                LOG.warn("ExcalidrawJsBridge: unrecognised JS→Kotlin payload (discarded)")
            }
            else -> readyHandler(rawJson)
        }
    }

    companion object {

        private val LOG: Logger = Logger.getInstance(ExcalidrawJsBridge::class.java)

        /**
         * The stable JS window-function name called by [loadScene].
         *
         * Single source of truth for the Kotlin→JS scene-load channel.
         * The JS bundle (index.jsx) must expose this function on `window` so the
         * Kotlin side can load a scene JSON into the canvas.
         *
         * Referenced by [loadScene] when generating the JS call.
         */
        const val LOAD_SCENE_FN: String = "__excalidrawLoadScene__"

        /**
         * How long an export / PNG re-embedding may take before it is failed so later
         * requests are not blocked. Generous: a large drawing at 3x scale can take seconds.
         */
        const val REQUEST_TIMEOUT_MS: Long = 60_000L

        /** Set to `true` by the web app once it is ready (read by [installReadyProbe]). */
        const val PAGE_READY_FLAG: String = "__excalidrawPageReady__"

        /**
         * The stable JS window-function name installed by [installReturnChannel].
         *
         * Symmetrical to `window.__excalidrawLoadScene__` (the Kotlin→JS channel).
         * The JS bundle (index.jsx) calls this function to post messages to Kotlin
         * via the JBCefJSQuery back-channel.
         *
         * This constant is the single source of truth for the name — referenced by
         * [installReturnChannel] when generating the JS definition and testable in
         * [ExcalidrawJsBridgeTest] without hard-coding the string.
         */
        const val RETURN_CHANNEL_FN: String = "__excalidrawPostToKotlin__"

        /**
         * The stable JS window-function name called by [sendThemeUpdate].
         *
         * Single source of truth for the Kotlin→JS theme-update channel.
         * The JS bundle (index.jsx) must expose this function on `window` so the
         * Kotlin side can set the Excalidraw theme after the page has loaded.
         *
         * Referenced by [sendThemeUpdate] when generating the JS call, and
         * independently testable via [ExcalidrawJsBridgeThemeTest.THEME_FN constant].
         */
        const val THEME_FN: String = "__excalidrawSetTheme__"

        /**
         * The stable JS window-function name called by [zoomBy].
         *
         * Single source of truth for the Kotlin→JS zoom-by channel. The JS bundle
         * (index.jsx) must expose this function on `window` so the Kotlin side can
         * trigger a canvas zoom with the given multiplicative factor and zoom point.
         */
        const val ZOOM_FN: String = "__excalidrawZoomBy__"

        /**
         * The stable JS window-function name called by [requestExport].
         *
         * Single source of truth for the Kotlin→JS export-trigger channel.
         * The JS bundle (index.jsx) must expose this function on `window` so the
         * Kotlin side can trigger an export operation with the given format and scale.
         *
         * Referenced by [requestExport] when generating the JS call, and
         * independently testable via [ExcalidrawJsBridgeExportTest.EXPORT_FN constant].
         */
        const val EXPORT_FN: String = "__excalidrawExport__"

        /**
         * The stable JS window-function name called by [requestPngExtract].
         *
         * Single source of truth for the Kotlin→JS PNG-extraction channel.
         * The JS bundle (index.jsx) must expose this function on `window` so the
         * Kotlin side can trigger a PNG scene extraction with the given data URL.
         *
         * Referenced by [requestPngExtract] when generating the JS call, and
         * independently testable via [ExcalidrawJsBridgePngTest.LOAD_PNG_FN constant].
         */
        const val LOAD_PNG_FN: String = "__excalidrawLoadPng__"

        /**
         * The stable JS window-function name called by [requestPngExport].
         *
         * Single source of truth for the Kotlin→JS PNG-export channel.
         * The JS bundle (index.jsx) must expose this function on `window` so the
         * Kotlin side can trigger a PNG re-embed operation with the given scene JSON.
         *
         * Referenced by [requestPngExport] when generating the JS call, and
         * independently testable via [ExcalidrawJsBridgePngTest.EXPORT_PNG_FN constant].
         */
        const val EXPORT_PNG_FN: String = "__excalidrawExportPng__"

        /**
         * Stable JS window-function name called by [addLibrary] to merge fetched
         * library items into the editor's library via excalidrawAPI.updateLibrary.
         */
        const val ADD_LIBRARY_FN: String = "__excalidrawAddLibrary__"

        /**
         * Stable JS window-function name called by [loadLibrary] to replace the editor's
         * library with the persisted items at load time.
         */
        const val LOAD_LIBRARY_FN: String = "__excalidrawLoadLibrary__"

        /**
         * Stable JS window-function name installed by [installClipboardBridge]; the
         * navigator.clipboard shim calls it to round-trip a clipboard request to Kotlin.
         */
        const val CLIPBOARD_FN: String = "__excalidrawClipboard__"

        /**
         * Handles a clipboard round-trip request from the JS shim installed by
         * [installClipboardBridge]. Returns synchronously; the actual clipboard access is
         * dispatched onto the EDT (see [runOnEdt]).
         *
         * Request shape: `{"op":"readText"}` or `{"op":"writeText","text":"..."}`.
         * Returns the clipboard text (readText) or an empty string (writeText / on any
         * failure) — a benign empty result is preferred to failing the JS promise, which
         * would surface as an Excalidraw paste error even for an empty clipboard.
         */
        internal fun handleClipboardRequest(request: String): JBCefJSQuery.Response {
            return try {
                val obj = JsonParser.parseString(request)?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: return JBCefJSQuery.Response("")
                val clipboard = SystemClipboardAccess()
                when (obj.get("op")?.asString) {
                    "readText" -> JBCefJSQuery.Response(runOnEdt { clipboard.readText() } ?: "")
                    "writeText" -> {
                        runOnEdt { clipboard.writeText(obj.get("text")?.asString ?: "") }
                        JBCefJSQuery.Response("")
                    }
                    else -> JBCefJSQuery.Response("")
                }
            } catch (e: Exception) {
                LOG.warn("ExcalidrawJsBridge: clipboard request failed", e)
                JBCefJSQuery.Response("")
            }
        }

        /**
         * Runs [action] on the EDT and blocks (this method itself already runs on a JCEF
         * query thread, not the EDT) until it completes, returning its result.
         *
         * Why this matters (the ~2s paste delay bug): [handleClipboardRequest] is invoked by
         * JCEF on one of its own query threads, not the Swing EDT. On macOS, touching
         * `Toolkit.getDefaultToolkit().getSystemClipboard()` from a thread other than the EDT
         * (which is the thread AWT/AppKit expects for all Toolkit/clipboard access) can incur
         * a multi-second stall while the JVM cross-thread-synchronises with the native AppKit
         * run loop — this, not [SystemClipboardAccess]'s own short lock-retry backoff, is what
         * produced the noticeable "paste appears ~2 seconds later" delay. Explicitly hopping
         * onto the EDT (where AWT/Clipboard access is fast and where CopyPasteManager and
         * every other IDE clipboard consumer already run) avoids that cross-thread stall.
         *
         * Falls back to running [action] directly on the calling thread when there is no
         * [ApplicationManager.getApplication] (headless/unit-test JVMs).
         */
        private fun <T> runOnEdt(action: () -> T): T? {
            val application = ApplicationManager.getApplication() ?: return action()
            var result: T? = null
            application.invokeAndWait({ result = action() }, ModalityState.any())
            return result
        }

        /**
         * Shared Gson instance — thread-safe for serialisation (Gson is immutable
         * after construction).  Used to encode the JSON payload into a JS string
         * literal: [Gson.toJson] with a [String] argument produces a properly
         * double-quote-escaped JSON string including surrounding quotes — safe for
         * direct embedding in a JS call.
         *
         * A03: serialisation is the only transformation applied; no string
         * concatenation of user/file data occurs.
         */
        private val GSON: Gson = Gson()

        /**
         * Production factory: creates a bridge backed by a real [JBCefBrowser].
         *
         * A [JBCefJSQuery] is created for the JS→Kotlin return channel (Ready and
         * SceneChange signals). The query injects a named function into each loaded
         * page via its [JBCefJSQuery.inject] mechanism; the web app calls that
         * function to signal readiness or to post scene-change events.
         *
         * Incoming payloads are untrusted and dispatched via [BridgeMessage.fromJson].
         * Malformed payloads are logged at WARN; no crash, no silent swallow.
         *
         * @param browser The [JBCefBrowser] instance that owns the JCEF client.
         * @param readyHandler Lambda invoked when the web app sends the Ready signal.
         * @param sceneChangeHandler Lambda invoked (on EDT via invokeLater) when the
         *   web app posts a sceneChange event.
         */
        fun create(
            browser: JBCefBrowserBase,
            readyHandler: (String) -> Unit = {},
            sceneChangeHandler: (Scene) -> Unit = {}
        ): ExcalidrawJsBridge {
            val jsQuery = JBCefJSQuery.create(browser)
            // Separate query for the clipboard request/response round-trip (its handler
            // returns a Response with the clipboard text; the main jsQuery is fire-and-forget).
            val clipboardQuery = JBCefJSQuery.create(browser)
            clipboardQuery.addHandler { request -> handleClipboardRequest(request) }

            val injector: (String) -> Unit = { jsCode ->
                // A03: jsCode is produced exclusively by [loadScene] via Gson
                // serialisation — it never contains untrusted/user data in executable form.
                browser.getCefBrowser().executeJavaScript(jsCode, browser.getCefBrowser().url ?: "", 0)
            }

            val bridge = ExcalidrawJsBridge(
                injector = injector,
                readyHandler = readyHandler,
                jsQueryDispose = {
                    jsQuery.dispose()
                    clipboardQuery.dispose()
                },
                sceneChangeHandler = sceneChangeHandler,
                // A03: jsQuery.inject(payloadVar) produces the safe native
                // JCEF query call expression — no user data concatenation.
                jsQueryInject = { payloadVar -> jsQuery.inject(payloadVar) },
                // Three-arg inject: request payload + onSuccess/onFailure callbacks, so the
                // clipboard text flows back to the JS shim. A03: same safe native call.
                clipboardInject = { req, ok, err -> clipboardQuery.inject(req, ok, err) },
                timeouts = TimeoutScheduler.app()
            )

            // Register the JS→Kotlin handler.  The handler receives the raw string
            // sent from JS via the query function.  A03: we do not execute the
            // received string as code — we only parse it via Gson.
            jsQuery.addHandler { message ->
                val parsed = BridgeMessage.fromJson(message)
                bridge.dispatch(message, parsed)
                null // null = no synchronous response required
            }

            return bridge
        }

        /**
         * Test factory: creates a bridge that calls [injector] for every
         * JS injection instead of talking to a real JCEF browser.
         *
         * In test mode the return channel is exercised via [simulateSceneChange]
         * rather than through a real JBCefJSQuery, so [jsQueryInject] defaults
         * to a stub that produces a recognisable placeholder expression — enough
         * for tests to assert that [installReturnChannel] was called and produced
         * a JS snippet containing [RETURN_CHANNEL_FN].
         *
         * @param injector Receives the full JS string that would be executed.
         * @param readyHandler Optional lambda for [simulateReadySignal] tests.
         * @param sceneChangeHandler Optional lambda for [simulateSceneChange] tests.
         */
        fun createForTest(
            injector: (String) -> Unit,
            readyHandler: (String) -> Unit = {},
            sceneChangeHandler: (Scene) -> Unit = {},
            timeouts: TimeoutScheduler = TimeoutScheduler.NEVER
        ): ExcalidrawJsBridge = ExcalidrawJsBridge(
            injector = injector,
            readyHandler = readyHandler,
            jsQueryDispose = null,
            sceneChangeHandler = sceneChangeHandler,
            // Stub: produces a placeholder expression so tests can assert the
            // installReturnChannel JS output without a real JBCefJSQuery.
            jsQueryInject = { payloadVar -> "window.__jsBridgeStub__($payloadVar)" },
            timeouts = timeouts
        )
    }
}

/**
 * A callback slot that fires at most once with the next value handed to [deliver],
 * on the EDT (falling back to a direct call outside a live [ApplicationManager]
 * context, e.g. unit tests).
 *
 * Replaces three hand-written copies of "store-once/clear/deliver-on-EDT" that
 * previously lived on [ExcalidrawJsBridge] as separate `@Volatile` fields
 * ([ExcalidrawJsBridge.registerExportResultCallback]/[ExcalidrawJsBridge.registerPngExtractedCallback]/
 * [ExcalidrawJsBridge.registerPngExportedCallback]) with near-identical dispatch code.
 *
 * Volatile so that a [set] from one thread (the registering caller) and a [deliver]
 * from another (the JCEF message-router thread) observe a consistent slot.
 */
private class OneShotCallback<T> {

    @Volatile
    private var callback: ((T) -> Unit)? = null

    /** Stores [cb] to be delivered at most once by the next [deliver] call. */
    fun set(cb: (T) -> Unit) {
        callback = cb
    }

    /**
     * If a callback is registered, clears the slot and invokes it with [value] exactly
     * once via [runOnEdtOrNow]. A no-op if no callback is registered.
     */
    fun deliver(value: T) {
        val cb = callback ?: return
        callback = null
        runOnEdtOrNow { cb(value) }
    }

    /** Clears the slot without delivering, so a pending callback never fires. */
    fun clear() {
        callback = null
    }
}

/**
 * Pairs asynchronous JS requests with their results: at most one request is in flight;
 * later ones wait in FIFO order. Each request gets an id that the page echoes back in
 * its result. If the page does not answer within the timeout (renderer crash, page
 * reload), the request completes with [timedOut] and the next one starts, so a lost
 * answer can never block later requests. A result whose id does not match the request
 * in flight (a late answer to a timed-out request) is dropped instead of being handed
 * to the wrong caller (specs/tla/PngAutosave.tla, specs/tla/ExportSlot.tla).
 *
 * Results are delivered on the EDT via [runOnEdtOrNow].
 */
private class SerialRequestChannel<T>(
    private val timeouts: TimeoutScheduler,
    private val timeoutMs: Long,
    private val timedOut: () -> T
) {
    private class InFlight<T>(val id: Long, val cb: (T) -> Unit, var cancelTimeout: () -> Unit = {})

    private val lock = Any()
    private var nextId = 1L
    private var inFlight: InFlight<T>? = null
    private val waiting = ArrayDeque<Pair<(T) -> Unit, (Long) -> Unit>>()

    /** Sends now if idle, otherwise queues [send] until earlier requests complete. */
    fun submit(cb: (T) -> Unit, send: (requestId: Long) -> Unit) {
        val started = synchronized(lock) {
            if (inFlight == null) begin(cb) else {
                waiting.addLast(cb to send)
                null
            }
        }
        if (started != null) launch(started, send)
    }

    /**
     * Completes the request in flight with [value] if [requestId] matches it (a null id
     * is taken to mean the request in flight), then starts the next queued one.
     */
    fun deliver(requestId: Long?, value: T) {
        complete(value) { current -> requestId == null || requestId == current.id }
    }

    /** Drops the in-flight and queued requests without delivering. */
    fun clear() {
        val cancel = synchronized(lock) {
            val c = inFlight?.cancelTimeout
            inFlight = null
            waiting.clear()
            c
        }
        cancel?.invoke()
    }

    private fun complete(value: T, matches: (InFlight<T>) -> Boolean) {
        var next: Pair<InFlight<T>, (Long) -> Unit>? = null
        val finished = synchronized(lock) {
            val current = inFlight ?: return
            if (!matches(current)) return
            inFlight = null
            waiting.removeFirstOrNull()?.let { (cb, send) -> next = begin(cb) to send }
            current
        }
        finished.cancelTimeout()
        runOnEdtOrNow { finished.cb(value) }
        next?.let { (request, send) -> launch(request, send) }
    }

    /** Must hold [lock]. */
    private fun begin(cb: (T) -> Unit): InFlight<T> = InFlight(nextId++, cb).also { inFlight = it }

    private fun launch(request: InFlight<T>, send: (Long) -> Unit) {
        request.cancelTimeout = timeouts.schedule(timeoutMs) {
            complete(timedOut()) { current -> current === request }
        }
        send(request.id)
    }
}
