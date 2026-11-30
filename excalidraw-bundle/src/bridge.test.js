import { describe, it, expect, vi, beforeEach } from "vitest";
import { installBridge, createReadySignal } from "./bridge.js";

/** Lets pending promise callbacks run. */
const settle = () => new Promise((r) => setTimeout(r, 0));

function fakeApi() {
  return {
    updateScene: vi.fn(),
    addFiles: vi.fn(),
    updateLibrary: vi.fn(),
    getSceneElements: () => [{ id: "a" }],
    getAppState: () => ({ zoom: { value: 1 } }),
    getFiles: () => ({}),
  };
}

function setup({ api = fakeApi(), overrides = {} } = {}) {
  const win = {
    atob: globalThis.atob,
    Blob: globalThis.Blob,
    XMLSerializer: class {
      serializeToString() {
        return "<svg/>";
      }
    },
  };
  const sent = [];
  const deps = {
    getApi: () => api,
    getTheme: () => "dark",
    setTheme: vi.fn(),
    send: (payload) => sent.push(JSON.parse(payload)),
    exportToSvg: vi.fn(() => Promise.resolve({})),
    loadFromBlob: vi.fn(() => Promise.resolve({ elements: [{ id: "x" }], appState: {}, files: {} })),
    renderPngBase64: vi.fn(() => Promise.resolve("UE5H")),
    ...overrides,
  };
  installBridge(win, deps);
  return { win, sent, deps, api };
}

describe("ready signal (specs/tla/LoadRace.tla)", () => {
  it("is sent only once both the functions and the API exist, in either order", () => {
    for (const order of [["functionsInstalled", "apiSet"], ["apiSet", "functionsInstalled"]]) {
      const win = {};
      const sent = [];
      let apiSet = false;
      const signal = createReadySignal(win, () => apiSet, (p) => sent.push(JSON.parse(p)));

      if (order[0] === "apiSet") apiSet = true;
      signal[order[0]]();
      expect(sent).toEqual([]);
      expect(win.__excalidrawPageReady__).toBeUndefined();

      apiSet = true;
      signal[order[1]]();
      expect(sent).toEqual([{ type: "ready" }]);
      expect(win.__excalidrawPageReady__).toBe(true);
    }
  });
});

describe("__excalidrawLoadScene__", () => {
  it("applies the scene with the IDE theme and acks sceneLoaded", () => {
    const { win, sent, api } = setup();
    win.__excalidrawLoadScene__(JSON.stringify({ scene: { elements: [{ id: "e" }], appState: { theme: "light" } } }));

    expect(api.updateScene).toHaveBeenCalledWith({ elements: [{ id: "e" }], appState: { theme: "dark" } });
    expect(sent).toEqual([{ type: "sceneLoaded" }]);
  });

  it("does not ack when the API is not ready or the JSON is malformed", () => {
    const noApi = setup({ api: null });
    noApi.win.__excalidrawLoadScene__(JSON.stringify({ scene: {} }));
    expect(noApi.sent).toEqual([]);

    const bad = setup();
    bad.win.__excalidrawLoadScene__("{ not json");
    expect(bad.sent).toEqual([]);
  });
});

describe("__excalidrawExport__ always answers exactly once (specs/tla/ExportSlot.tla)", () => {
  it.each([
    ["no API", { api: null }, "svg"],
    ["unsupported format", {}, "gif"],
    ["svg export fails", { overrides: { exportToSvg: () => Promise.reject(new Error("boom")) } }, "svg"],
    ["png render fails", { overrides: { renderPngBase64: () => Promise.reject(new Error("boom")) } }, "png"],
  ])("with an error when %s", async (_name, opts, format) => {
    const { win, sent } = setup(opts);
    win.__excalidrawExport__(format, 1);
    await settle();

    expect(sent).toHaveLength(1);
    expect(sent[0].type).toBe("exportResult");
    expect(sent[0].error).toBeTruthy();
  });

  it("with the data on success", async () => {
    const svg = setup();
    svg.win.__excalidrawExport__("svg", 1);
    const png = setup();
    png.win.__excalidrawExport__("png", 2);
    await settle();

    expect(svg.sent).toEqual([{ type: "exportResult", format: "svg", data: "<svg/>" }]);
    expect(png.sent).toEqual([{ type: "exportResult", format: "png", data: "UE5H" }]);
  });
});

describe("__excalidrawExportPng__ always answers exactly once", () => {
  const scene = JSON.stringify({ elements: [{ id: "a" }, { id: "gone", isDeleted: true }], appState: {} });

  it("with an error when the API is not ready", () => {
    const { win, sent } = setup({ api: null });
    win.__excalidrawExportPng__(scene, 1);
    expect(sent).toEqual([{ type: "pngExported", error: "Excalidraw API not ready" }]);
  });

  it("with an error when rendering fails or the scene is malformed", async () => {
    const failing = setup({ overrides: { renderPngBase64: () => Promise.reject(new Error("boom")) } });
    failing.win.__excalidrawExportPng__(scene, 1);
    const malformed = setup();
    malformed.win.__excalidrawExportPng__("{ not json", 1);
    await settle();

    expect(failing.sent).toEqual([{ type: "pngExported", error: "boom" }]);
    expect(malformed.sent).toHaveLength(1);
    expect(malformed.sent[0].error).toBeTruthy();
  });

  it("renders without deleted elements, embeds the scene and clamps the scale", async () => {
    const { win, sent, deps } = setup();
    win.__excalidrawExportPng__(scene, 9);
    await settle();

    const [elements, appState, , scale] = deps.renderPngBase64.mock.calls[0];
    expect(elements).toEqual([{ id: "a" }]);
    expect(appState.exportEmbedScene).toBe(true);
    expect(scale).toBe(1);
    expect(sent).toEqual([{ type: "pngExported", base64Png: "UE5H" }]);
  });
});

describe("__excalidrawLoadPng__", () => {
  const dataUrl = "data:image/png;base64,iVBORw0KGgo=";

  it("loads the embedded scene and reports it", async () => {
    const { win, sent, api } = setup();
    win.__excalidrawLoadPng__(dataUrl);
    await settle();

    expect(api.updateScene).toHaveBeenCalledWith({ elements: [{ id: "x" }], appState: {} });
    expect(sent).toHaveLength(1);
    expect(sent[0].type).toBe("pngExtracted");
    expect(JSON.parse(sent[0].sceneJson).elements).toEqual([{ id: "x" }]);
  });

  it("clears the canvas and reports an error when the PNG has no scene", async () => {
    const { win, sent, api } = setup({ overrides: { loadFromBlob: () => Promise.reject(new Error("INVALID")) } });
    win.__excalidrawLoadPng__(dataUrl);
    await settle();

    expect(api.updateScene).toHaveBeenCalledWith({ elements: [], appState: {} });
    expect(sent).toEqual([{ type: "pngExtracted", error: "INVALID" }]);
  });
});

describe("request ids are echoed so Kotlin can match late answers", () => {
  it("in every exportResult reply, success or error", async () => {
    const ok = setup();
    ok.win.__excalidrawExport__("svg", 1, 7);
    const bad = setup({ api: null });
    bad.win.__excalidrawExport__("svg", 1, 8);
    await settle();

    expect(ok.sent[0].requestId).toBe(7);
    expect(bad.sent[0].requestId).toBe(8);
  });

  it("in every pngExported reply, success or error", async () => {
    const ok = setup();
    ok.win.__excalidrawExportPng__("{}", 1, 3);
    const noApi = setup({ api: null });
    noApi.win.__excalidrawExportPng__("{}", 1, 4);
    const malformed = setup();
    malformed.win.__excalidrawExportPng__("{ bad", 1, 5);
    await settle();

    expect(ok.sent[0]).toEqual({ type: "pngExported", base64Png: "UE5H", requestId: 3 });
    expect(noApi.sent[0].requestId).toBe(4);
    expect(malformed.sent[0].requestId).toBe(5);
  });
});
