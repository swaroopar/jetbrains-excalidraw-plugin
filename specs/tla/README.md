# TLA+ models

Small TLA+ models of the plugin's concurrent flows (JCEF load, Kotlin↔JS bridge,
debounced autosave). TLC explores every interleaving of the modelled steps and
reports a step-by-step trace when a property breaks.

Each model has a `Fixed` constant:

- `Fixed = FALSE` — the code as it is today.
- `Fixed = TRUE` — the proposed fix. It must pass every property.

## Run

Needs Java 11+ and [`tla2tools.jar`](https://github.com/tlaplus/tlaplus/releases)
(not a project dependency; download it once).

```bash
TLA2TOOLS=~/.cache/tla/tla2tools.jar specs/tla/check.sh            # all models
TLA2TOOLS=~/.cache/tla/tla2tools.jar specs/tla/check.sh CloseFlush # one model
```

Each failing property writes its counterexample to `specs/tla/trace-<Model>-<Property>.txt`
(git-ignored). The script exits non-zero only if a `Fixed = TRUE` model fails or TLC errors.

## Models and findings (2026-11-30)

| Model | What it covers | Today (`Fixed = FALSE`) | Proposed fix (`Fixed = TRUE`) |
|---|---|---|---|
| `PngAutosave` | `.excalidraw.png` extract gate, debounce, `pngExported` one-shot slot | `NeverWriteStale` passes (PR #20 gate holds). `QuiescentSaved`, `NoRollback`, `ModifiedHonest`, `EventuallyExtracted` **fail** | Request id per export, drop stale results, wait for API before extracting: all pass |
| `CloseFlush` | Closing the editor with a pending debounced write | `NoLossOnClose` **fails** | Flush the pending write in `dispose()`: passes |
| `ExternalChange` | File changed by git/another tool while open | `ExternalKept` **fails** | Reload/merge the canvas on a VFS/Document change: passes |
| `LoadRace` | `loadEnd` vs React mount for `.excalidraw` | `OriginalKept` **fails** | Queue JS calls until the API exists **and** arm autosave on a "scene loaded" ack: passes (arming at `loadEnd` alone still fails) |
| `ExportSlot` | Overlapping SVG/PNG exports | `RightContent`, `AllWritten` **fail** | Request id per export: passes |
| `ThemeSync` | IDE theme → canvas, incl. Excalidraw's internal reset | `EventuallyInSync` **fails** | Wait for the page's ready signal: passes |

### Root causes (6)

1. **No request id on `pngExported`** (`OneShotCallback` has one slot). With two PNG saves in
   flight, the first result is written by the second callback and the second result is
   dropped, so the file stays one edit behind while `isModified` is false. If renders finish
   out of order, an older PNG can also overwrite a newer one.
2. **`setModified(false)` on any `Saved`** (`AutosaveController`), even when the saved scene is
   older than the canvas.
3. **No ready handshake between page and Kotlin.** `window.__excalidraw*__` are defined in a
   React `useEffect`, and React 19 `createRoot().render()` is scheduled, not synchronous, so
   `loadEnd` does not guarantee they exist. If a call runs first: JSON scene not loaded and the
   next edit overwrites the file, PNG scene never extracted and all saves are skipped, or a
   theme push is lost. Timing-dependent; not yet reproduced in a real IDE.
4. **No flush on close.** `dispose()` cancels the 500 ms debounce, so edits made in the last
   500 ms before closing the tab or the IDE are lost.
5. **No reload on external change.** The canvas is read once; the next autosave writes the
   whole canvas over changes made by git or other tools.
6. **No request id on `exportResult`** (export actions). Overlapping exports can write one
   export's content into the other's file, or drop it.

TLA+ has no clock, so a trace shows that an ordering is *possible*, not that it is likely.
Confirm each finding with a unit test (for example with `ManualScheduler`) before fixing it.
