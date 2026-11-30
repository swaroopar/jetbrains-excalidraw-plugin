import React from "react";
import { createRoot } from "react-dom/client";
import { Excalidraw, exportToSvg, exportToBlob, loadFromBlob } from "@excalidraw/excalidraw";
import "@excalidraw/excalidraw/index.css";
import { installBridge, createReadySignal, VALID_THEMES } from "./bridge.js";

/**
 * sendToKotlin — posts a JSON payload to the Kotlin side via the stable
 * return-channel function installed by ExcalidrawJsBridge.installReturnChannel().
 *
 * Kotlin defines `window.__excalidrawPostToKotlin__` in the loadEnd callback
 * (before the first onChange can fire). This is the JS→Kotlin counterpart of
 * `window.__excalidrawLoadScene__` (the Kotlin→JS channel).
 *
 * Security (A03): no eval(), no Function(code), no remote fetch. The payload
 * is a plain JSON string produced by JSON.stringify — no executable code.
 *
 * Guard: if the function is not yet available (e.g. during the very first
 * render cycle before the JCEF bridge has run loadEnd), the call is skipped.
 */
function sendToKotlin(payload) {
  if (typeof window.__excalidrawPostToKotlin__ === "function") {
    window.__excalidrawPostToKotlin__(payload);
  }
}

/**
 * renderPngBase64 — rasterises a scene to a Base64-encoded PNG string.
 *
 * The shared render step behind both window.__excalidrawExport__'s "png" branch
 * (export-to-file, current live canvas state) and window.__excalidrawExportPng__
 * (autosave re-embedding, a caller-supplied scene) — the two previously had
 * near-identical exportToBlob + FileReader + strip-data-url-prefix logic, so a
 * bug in that decode/encode path had to be fixed twice.
 *
 * Returns a Promise resolving to the Base64 string (no data-URL prefix).
 */
function renderPngBase64(elements, appState, files, scale) {
  return exportToBlob({
    elements: elements,
    appState: appState,
    files: files,
    mimeType: "image/png",
    // exportToBlob has no `scale` option (it is silently ignored). The only way to
    // render at a higher pixel scale is getDimensions, which sizes the canvas and
    // tells the renderer how much to scale the drawing.
    getDimensions: function (width, height) {
      return { width: width * scale, height: height * scale, scale: scale };
    },
  }).then(function (blob) {
    return new Promise(function (resolve) {
      var reader = new FileReader();
      reader.onload = function (e) {
        var dataUrl = e.target.result;
        resolve(dataUrl.replace(/^data:[^;]+;base64,/, ""));
      };
      reader.readAsDataURL(blob);
    });
  });
}

/**
 * initialTheme — reads the `?theme=light|dark` query param that
 * ExcalidrawJcefHost.startUrlWithTheme() appends to the page URL (computed from the
 * IDE's current LookAndFeel at navigation time) and validates it against
 * VALID_THEMES.
 *
 * Fixes the light-then-dark flash: without this, App() always started from
 * React.useState("light") and only switched to "dark" once Kotlin called
 * window.__excalidrawSetTheme__ after loadEnd — visible to the user as a flash of
 * light mode before the correct dark theme applied. Seeding useState from the URL
 * means the very first paint already matches the IDE theme.
 *
 * A03: the raw query value is never trusted directly — it is only used if it is an
 * exact match in the VALID_THEMES whitelist; any other value (or absence) falls
 * back to "light".
 */
function initialTheme() {
  try {
    var params = new URLSearchParams(window.location.search);
    var theme = params.get("theme");
    return VALID_THEMES.indexOf(theme) !== -1 ? theme : "light";
  } catch (e) {
    return "light";
  }
}

/**
 * App — wrapper component that owns the theme state and exposes the
 * window.__excalidrawSetTheme__ and window.__excalidrawExport__ global functions
 * for Kotlin→JS communication.
 *
 * Architecture (arc42-slice task-05-006, task-06-006):
 * - React.useState("light") tracks the current Excalidraw theme.
 * - React.useRef(null) holds the Excalidraw API ref for scene access.
 * - window.__excalidrawSetTheme__(newTheme) is registered once via useEffect
 *   (empty dependency list) so it is available after the first render.
 * - window.__excalidrawExport__(format, scale) is registered once via useEffect
 *   (empty dependency list); uses excalidrawAPIRef to access scene state.
 * - The theme setter validates the input against VALID_THEMES (A03: whitelist).
 * - The export function validates format against VALID_EXPORT_FORMATS (A03: whitelist).
 * - No eval(), no Function(code), no string interpolation for code execution.
 *
 * JCEF's loadEnd does NOT guarantee these functions exist: createRoot().render() is
 * scheduled, so React may mount after loadEnd. Once both the functions and the
 * Excalidraw API exist, the page sets window.__excalidrawPageReady__ and posts
 * { type: "ready" }; Kotlin waits for that before pushing the scene, PNG extraction
 * or theme (specs/tla/LoadRace.tla). If the return channel was not installed yet,
 * Kotlin's ready probe (ExcalidrawJsBridge.installReadyProbe) asks again.
 */
function App() {
  var themeState = React.useState(initialTheme);
  var theme = themeState[0];
  var setTheme = themeState[1];

  /**
   * excalidrawAPIRef — holds the Excalidraw API instance once the component mounts.
   * Used by window.__excalidrawExport__ to access scene elements, app state, and files.
   */
  var excalidrawAPIRef = React.useRef(null);
  var readySignalRef = React.useRef(null);
  if (readySignalRef.current === null) {
    readySignalRef.current = createReadySignal(
      window,
      function () { return excalidrawAPIRef.current !== null; },
      sendToKotlin
    );
  }

  /**
   * themeRef — always mirrors the current `theme` state (IDE-driven, confirmed
   * correct on every render). Read by window.__excalidrawLoadScene__ instead of
   * api.getAppState().theme, because Excalidraw's own internal appState.theme can
   * independently regress to its own default ("light") by the time the scene-load
   * bridge call runs, so it is not a trustworthy source of "the current theme".
   */
  var themeRef = React.useRef(theme);
  themeRef.current = theme;

  React.useEffect(function () {
    installBridge(window, {
      getApi: function () { return excalidrawAPIRef.current; },
      getTheme: function () { return themeRef.current; },
      setTheme: setTheme,
      send: sendToKotlin,
      exportToSvg: exportToSvg,
      loadFromBlob: loadFromBlob,
      renderPngBase64: renderPngBase64,
    });
    readySignalRef.current.functionsInstalled();
  }, []);

  return React.createElement(Excalidraw, {
    theme: theme,
    excalidrawAPI: function (api) {
      excalidrawAPIRef.current = api;
      readySignalRef.current.apiSet();
    },
    UIOptions: {
      canvasActions: {
        export: false,
        loadScene: false,
      },
    },
    onChange: function (elements, appState, files) {
      // Self-healing theme guard: Excalidraw's own internal scene
      // initialization can asynchronously reset appState.theme back to its
      // default ("light") shortly after __excalidrawLoadScene__ correctly
      // applies the IDE's theme (a race with Excalidraw's internal restore
      // logic, observed even after explicitly stamping the theme on load).
      // Any onChange callback -- which fires on that internal reset too --
      // is used to immediately re-assert the authoritative theme so the
      // canvas can't get stuck showing the wrong one.
      if (appState && appState.theme !== themeRef.current && excalidrawAPIRef.current) {
        excalidrawAPIRef.current.updateScene({ appState: { theme: themeRef.current } });
      }
      // files (a BinaryFiles map of fileId -> {dataURL, mimeType, ...}) must be
      // forwarded too, not just elements/appState -- otherwise the Kotlin side's
      // tracked Scene loses any embedded raster images (e.g. pasted from another
      // app) on the very next save, since window.__excalidrawExportPng__ renders
      // from Kotlin's own Scene.files rather than the live canvas state.
      var payload = JSON.stringify({
        type: "sceneChange",
        elements: elements,
        appState: appState,
        files: files,
      });
      sendToKotlin(payload);
    },
    // Persist the library on every change (add/remove/reorder) so it survives IDE
    // restarts. Kotlin saves the full items and restores them on the next open via
    // __excalidrawLoadLibrary__ (the opaque origin disables Excalidraw's own IndexedDB).
    onLibraryChange: function (libraryItems) {
      sendToKotlin(JSON.stringify({ type: "libraryChange", libraryItems: libraryItems }));
    },
  });
}

var rootElement = document.getElementById("root");
var root = createRoot(rootElement);

root.render(React.createElement(App, null));
