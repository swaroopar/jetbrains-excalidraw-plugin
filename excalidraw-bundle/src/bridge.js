/**
 * The Kotlin<->JS bridge functions (window.__excalidraw*__), installed by App's
 * useEffect in index.jsx.
 *
 * Kept free of React and Excalidraw imports so it can be unit-tested with fakes
 * (bridge.test.js): everything it needs from the app comes in through `deps`.
 *
 * @param win  the window object to install the functions on
 * @param deps {
 *   getApi():   the Excalidraw API, or null before it is set
 *   getTheme(): the current IDE-driven theme ("light" | "dark")
 *   setTheme(theme): React state setter for the theme
 *   send(payload): posts a JSON string to Kotlin (window.__excalidrawPostToKotlin__)
 *   exportToSvg, loadFromBlob: Excalidraw utilities
 *   renderPngBase64(elements, appState, files, scale): Promise<base64 PNG>
 * }
 */

export var VALID_THEMES = ["light", "dark"];
export var VALID_EXPORT_FORMATS = ["svg", "png"];

export function installBridge(win, deps) {
  /**
   * Returns a function that posts a reply to Kotlin, echoing the request id Kotlin
   * passed in (if any) so a late answer to a timed-out request can be recognised
   * and dropped instead of reaching the next caller.
   */
  function replier(requestId) {
    return function (message) {
      if (requestId !== undefined && requestId !== null) {
        message.requestId = requestId;
      }
      deps.send(JSON.stringify(message));
    };
  }

  /**
   * win.__excalidrawSetTheme__(newTheme) — Kotlin→JS theme-update channel.
   *
   * Security (A03):
   * - newTheme is validated against VALID_THEMES whitelist before use.
   * - setTheme() is a plain React state setter; no code execution.
   * - No eval(), no Function(code), no template-literal string execution.
   */
  win.__excalidrawSetTheme__ = function (newTheme) {
    if (VALID_THEMES.indexOf(newTheme) !== -1) {
      deps.setTheme(newTheme);
    }
  };

  /**
   * win.__excalidrawZoomBy__(factor, atX, atY) — Kotlin→JS zoom-by channel.
   *
   * factor (number): multiplicative zoom factor (e.g. 1.1 = 10% larger, 0.9 = 10% smaller).
   * atX, atY (number): the zoom point in the browser's coordinate space (the cursor
   * position within the page). Falls back to the canvas center when not provided.
   *
   * Zooms the canvas around the given point, using Excalidraw's own zoom-around-point
   * formula (the same one the zoom-in/out actions and ctrl+wheel use) so the cursor
   * point stays stable across the zoom. The zoom value is clamped to Excalidraw's own
   * range (MIN_ZOOM = 0.1, MAX_ZOOM = 30).
   *
   * Security (A03): factor/atX/atY are plain numbers — no untrusted data, no eval.
   */
  win.__excalidrawZoomBy__ = function (factor, atX, atY) {
    var api = deps.getApi();
    if (!api || typeof factor !== "number" || !isFinite(factor) || factor <= 0) {
      return;
    }
    var state = api.getAppState();
    var currentZoom = state.zoom ? state.zoom.value : 1;
    var newZoom = Math.max(0.1, Math.min(30, currentZoom * factor));
    if (newZoom === currentZoom) {
      return;
    }
    var offX = state.offsetLeft || 0;
    var offY = state.offsetTop || 0;
    var vw = state.width || 0;
    var vh = state.height || 0;
    var px = (typeof atX === "number" && isFinite(atX)) ? atX : vw / 2;
    var py = (typeof atY === "number" && isFinite(atY)) ? atY : vh / 2;
    var viewportX = px + offX;
    var viewportY = py + offY;
    var n = viewportX - offX;
    var i = viewportY - offY;
    var a = currentZoom;
    var newScrollX = state.scrollX + (n - n / a) + (-(n - n / newZoom));
    var newScrollY = state.scrollY + (i - i / a) + (-(i - i / newZoom));
    api.updateScene({
      appState: { scrollX: newScrollX, scrollY: newScrollY, zoom: { value: newZoom } },
    });
  };

  /**
   * win.__excalidrawLoadScene__(json) — Kotlin->JS channel that loads a
   * persisted .excalidraw scene (elements + appState + files) into the canvas.
   *
   * json is `{"type":"loadScene","scene":{...ExcalidrawScene...}}`, produced by
   * BridgeMessage.LoadScene.toJson() and called once per file open, right after
   * installReturnChannel() (loadScene) and before the initial pushCurrentTheme()
   * call.
   *
   * Theme handling: the saved scene's own appState.theme reflects whatever mode
   * the file happened to be in when it was last saved (often "light", since
   * that's Excalidraw's own default) -- it must NOT override the theme the IDE
   * is currently driving. We explicitly stamp the live appState theme (read
   * back from the API right before applying) onto the incoming appState so a
   * scene saved in light mode never regresses an IDE dark-mode session back to
   * light. This is what fixes existing/previously-saved files always opening in
   * light mode regardless of the IDE's theme.
   *
   * Security (A03): json is parsed via JSON.parse (no eval()); malformed input
   * is caught and the canvas is simply left as-is (already blank/new) rather
   * than throwing.
   */
  win.__excalidrawLoadScene__ = function (json) {
    var api = deps.getApi();
    if (!api) {
      return;
    }
    try {
      var payload = JSON.parse(json);
      var scene = (payload && payload.scene) || {};
      var files = scene.files || {};
      var fileArray = Object.keys(files).map(function (k) { return files[k]; });
      if (fileArray.length > 0 && typeof api.addFiles === "function") {
        try { api.addFiles(fileArray); } catch (e) { /* ignore */ }
      }
      var currentTheme = deps.getTheme();
      api.updateScene({
        elements: scene.elements || [],
        appState: Object.assign({}, scene.appState || {}, { theme: currentTheme }),
      });
      // Ack: Kotlin arms autosave only now (specs/tla/LoadRace.tla). Not sent when
      // the scene could not be applied, so a blank canvas is never saved over the file.
      deps.send(JSON.stringify({ type: "sceneLoaded" }));
    } catch (e) {
      // Malformed scene JSON: leave the canvas as-is rather than crash.
    }
  };

  /**
   * win.__excalidrawAddLibrary__(itemsJson) — Kotlin->JS channel that merges
   * library items into the editor's library. itemsJson is a JSON array of
   * Excalidraw library items (parsed/normalised by the Kotlin side from the
   * .excalidrawlib the user picked in the in-IDE library browser).
   *
   * Deliberately uses only the existing api.updateLibrary (no extra package
   * imports and no IndexedDB) — the opaque excalidraw:// origin disables
   * IndexedDB, so the library-persistence code paths must be avoided. This is an
   * inert function until invoked, so it cannot affect initial render.
   */
  win.__excalidrawAddLibrary__ = function (itemsJson) {
    var api = deps.getApi();
    if (!api || typeof itemsJson !== "string") {
      return;
    }
    try {
      var items = JSON.parse(itemsJson);
      if (!Array.isArray(items) || items.length === 0) {
        return;
      }
      api.updateLibrary({ libraryItems: items, merge: true, openLibraryMenu: true });
    } catch (e) {
      /* malformed items — ignore */
    }
  };

  /**
   * win.__excalidrawLoadLibrary__(itemsJson) — Kotlin->JS channel that REPLACES the
   * library with the persisted items at load time (merge:false). Same in-memory path as
   * __excalidrawAddLibrary__ (no IndexedDB).
   */
  win.__excalidrawLoadLibrary__ = function (itemsJson) {
    var api = deps.getApi();
    if (!api || typeof itemsJson !== "string") {
      return;
    }
    try {
      var items = JSON.parse(itemsJson);
      if (!Array.isArray(items) || items.length === 0) {
        return;
      }
      api.updateLibrary({ libraryItems: items, merge: false });
    } catch (e) {
      /* malformed items — ignore */
    }
  };

  /**
   * win.__excalidrawExport__(format, scale, requestId) — Kotlin→JS export channel.
   *
   * Parameters:
   *   format (string): "svg" or "png" — validated against VALID_EXPORT_FORMATS.
   *   scale  (number): scaling factor for PNG export (e.g. 1.0, 2.0).
   *   requestId (number): echoed in the reply so Kotlin can drop late answers.
   *
   * Behavior:
   * - Always answers with exactly one exportResult: Kotlin serializes exports and
   *   waits for each answer before sending the next (specs/tla/ExportSlot.tla), so
   *   every failure path answers with { error } instead of returning silently.
   * - Guard: answers with an error if deps.getApi() is null (API not ready).
   * - Guard: answers with an error if format is not in VALID_EXPORT_FORMATS (A03 whitelist).
   * - Retrieves scene elements, appState, and files from the Excalidraw API.
   * - For "svg": calls exportToSvg, serializes the SVGSVGElement via XMLSerializer,
   *   then posts the result to Kotlin via sendToKotlin.
   * - For "png": delegates to renderPngBase64 (shared with win.__excalidrawExportPng__)
   *   then posts the resulting Base64 string to Kotlin via sendToKotlin.
   * - Result JSON: { type: "exportResult", format: <format>, data: <serialized> }
   *
   * Security (A03):
   * - format is validated against VALID_EXPORT_FORMATS whitelist; no injection possible.
   * - No eval(), no Function(code), no remote fetch.
   * - JSON.stringify used for safe serialization — no string concatenation for code.
   */
  win.__excalidrawExport__ = function (format, scale, requestId) {
    var safeFormat = typeof format === "string" ? format : "";
    var reply = replier(requestId);
    function fail(e) {
      reply({
        type: "exportResult",
        format: safeFormat,
        data: "",
        error: (e && e.message) ? e.message : String(e || "unknown error"),
      });
    }
    var api = deps.getApi();
    if (!api) {
      fail("Excalidraw API not ready");
      return;
    }

    if (VALID_EXPORT_FORMATS.indexOf(format) === -1) {
      fail("unsupported export format");
      return;
    }

    try {
      var els = api.getSceneElements();
      var state = api.getAppState();
      var files = api.getFiles();

      if (format === "svg") {
        deps.exportToSvg({ elements: els, appState: state, files: files })
          .then(function (svg) {
            var data = new win.XMLSerializer().serializeToString(svg);
            reply({ type: "exportResult", format: "svg", data: data });
          })
          .catch(fail);
      } else {
        deps.renderPngBase64(els, state, files, scale).then(function (base64) {
          reply({ type: "exportResult", format: "png", data: base64 });
        }).catch(fail);
      }
    } catch (e) {
      fail(e);
    }
  };

  /**
   * win.__excalidrawLoadPng__(dataUrl) — Kotlin->JS PNG-extraction channel.
   *
   * Receives a data URL (data:image/png;base64,...), converts it to a Blob
   * using atob + Uint8Array (no fetch, no remote request), calls loadFromBlob
   * to extract the embedded Excalidraw scene, updates the canvas, and posts
   * the extracted sceneJson back to Kotlin via sendToKotlin.
   *
   * Security (A03):
   * - No eval(), no Function(code), no fetch to remote URLs.
   * - dataUrl is decoded only via win.atob() (standard browser API).
   * - Error paths are caught and reported via sendToKotlin, no crash.
   * - No window.__bridge, no string-concatenation for code execution.
   */
  win.__excalidrawLoadPng__ = function (dataUrl) {
    var api = deps.getApi();
    if (!api) {
      return;
    }
    try {
      var base64 = dataUrl.replace(/^data:[^;]+;base64,/, "");
      var binary = win.atob(base64);
      var bytes = new Uint8Array(binary.length);
      for (var i = 0; i < binary.length; i++) {
        bytes[i] = binary.charCodeAt(i);
      }
      var blob = new win.Blob([bytes], { type: "image/png" });
      deps.loadFromBlob(blob, null, null).then(function (data) {
        // Register embedded raster images (image elements reference these by
        // fileId). updateScene does NOT load the files store — addFiles does —
        // so without this, embedded images render as a broken-image placeholder.
        var files = data.files || {};
        var fileArray = Object.keys(files).map(function (k) { return files[k]; });
        if (fileArray.length > 0 && typeof api.addFiles === "function") {
          try { api.addFiles(fileArray); } catch (e) { /* ignore */ }
        }
        api.updateScene({
          elements: data.elements || [],
          appState: data.appState || {},
        });
        deps.send(JSON.stringify({
          type: "pngExtracted",
          sceneJson: JSON.stringify({
            type: "excalidraw",
            elements: data.elements || [],
            appState: data.appState || {},
            files: data.files || {},
            version: 2,
          }),
        }));
      }).catch(function (e) {
        // No embedded Excalidraw scene in this PNG (e.g. a plain raster), or it could
        // not be decoded as one. Open a blank, editable canvas so the user can draw and
        // save — the first save creates a proper .excalidraw.png with an embedded scene.
        // Clearing to empty makes the canvas state match the empty baseline the Kotlin
        // side seeds, so merely opening the file never rewrites it; only a real edit does.
        try { api.updateScene({ elements: [], appState: {} }); } catch (_e) { /* ignore */ }
        deps.send(JSON.stringify({
          type: "pngExtracted",
          error: (e && e.message) ? e.message : "unknown error",
        }));
      });
    } catch (e) {
      deps.send(JSON.stringify({
        type: "pngExtracted",
        error: (e && e.message) ? e.message : "unknown error",
      }));
    }
  };

  /**
   * win.__excalidrawExportPng__(sceneJson, scale, requestId) — Kotlin->JS PNG-export
   * channel. requestId is echoed in the reply so Kotlin can drop late answers.
   *
   * Receives a scene JSON string, parses it, and delegates to renderPngBase64
   * (shared with win.__excalidrawExport__'s "png" branch) with
   * exportEmbedScene:true so the PNG carries the embedded scene, then posts the
   * resulting Base64 string back to Kotlin via sendToKotlin.
   *
   * Security (A03):
   * - sceneJson is parsed via JSON.parse in try/catch — no eval(), no code exec.
   * - No window.__bridge, no remote fetch, no string-concatenation for code.
   * - Error paths are caught and reported via sendToKotlin, no crash.
   */
  win.__excalidrawExportPng__ = function (sceneJson, scale, requestId) {
    var reply = replier(requestId);
    var api = deps.getApi();
    if (!api) {
      // Always answer: Kotlin waits for this result before sending the next save.
      reply({ type: "pngExported", error: "Excalidraw API not ready" });
      return;
    }
    try {
      var scene = JSON.parse(sceneJson);
      // onChange reports deleted elements as { isDeleted: true } rather than removing
      // them from the array, and Excalidraw's exporter renders every element it is
      // handed (it does NOT skip deleted ones). So drop deleted elements here —
      // otherwise "removed" elements keep showing up in the exported PNG.
      var elements = (scene.elements || []).filter(function (el) { return !el.isDeleted; });
      // exportEmbedScene is read from appState (NOT as a top-level option). The scene
      // is embedded into the PNG only when the flag lives here; without it the saved
      // .excalidraw.png carries no scene and re-opens as a blank canvas.
      var appState = Object.assign({}, scene.appState || {}, { exportEmbedScene: true });
      // scale comes from the plugin settings (1x, 2x or 3x). Fall back to 1x for
      // anything unexpected so a bad value never produces a huge image.
      var pngScale = (typeof scale === "number" && scale >= 1 && scale <= 3) ? scale : 1;
      deps.renderPngBase64(elements, appState, scene.files || {}, pngScale).then(function (base64) {
        reply({ type: "pngExported", base64Png: base64 });
      }).catch(function (e) {
        reply({
          type: "pngExported",
          error: (e && e.message) ? e.message : "unknown error",
        });
      });
    } catch (e) {
      reply({
        type: "pngExported",
        error: (e && e.message) ? e.message : "unknown error",
      });
    }
  };
}

/**
 * Posts { type: "ready" } (and sets win.__excalidrawPageReady__ for Kotlin's probe)
 * once both the bridge functions are installed and the Excalidraw API is set — in
 * whichever order those happen. Kotlin waits for it before pushing anything
 * (specs/tla/LoadRace.tla). Kotlin tolerates repeats.
 *
 * @return { functionsInstalled(), apiSet() } — call each when that happens.
 */
export function createReadySignal(win, isApiSet, send) {
  var installed = false;
  function signalIfReady() {
    if (!installed || !isApiSet()) {
      return;
    }
    win.__excalidrawPageReady__ = true;
    send(JSON.stringify({ type: "ready" }));
  }
  return {
    functionsInstalled: function () {
      installed = true;
      signalIfReady();
    },
    apiSet: signalIfReady,
  };
}
