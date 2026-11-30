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

CI runs the same script (`.github/workflows/tla.yml`) on every change under
`specs/tla/`, with `tla2tools.jar` v1.7.4 pinned by checksum.

Each failing property writes its counterexample to `specs/tla/trace-<Model>-<Property>.txt`
(git-ignored). The script exits non-zero only if a `Fixed = TRUE` model fails or TLC errors.

## Models and findings

`Fixed = FALSE` is the design before the fixes, `Fixed = TRUE` the design as
implemented now. Each fix has a unit test that failed before it (see commits).

| Model | What it covers | Before (`Fixed = FALSE`) | Now (`Fixed = TRUE`) |
|---|---|---|---|
| `PngAutosave` | `.excalidraw.png` extract gate, debounce, PNG re-embedding | `NeverWriteStale` passes (PR #20 gate holds). `QuiescentSaved`, `NoRollback`, `ModifiedHonest`, `EventuallyExtracted` fail | All pass |
| `CloseFlush` | Closing the editor with a pending debounced write | `NoLossOnClose` fails | Passes |
| `ExternalChange` | File changed by git/another tool while open | `ExternalKept` fails | Both pass |
| `LoadRace` | `loadEnd` vs React mount for `.excalidraw` | `OriginalKept` fails | Passes |
| `ExportSlot` | Overlapping SVG/PNG exports | `RightContent`, `AllWritten` fail | Both pass |
| `ThemeSync` | IDE theme → canvas, incl. Excalidraw's internal reset | `EventuallyInSync` fails | Passes |

### Bugs found and how they were fixed

1. **Lost edit on close.** `dispose()` cancelled the 500 ms debounce.
   Fix: `AutosaveController.dispose()` writes unsaved edits once, without the browser
   (already disposed by then): `.excalidraw` via the Document, `.excalidraw.png` by
   embedding the scene into the existing image in Kotlin (`PngSceneEmbedder`, checked
   against Excalidraw's own PNG decoding in `png-metadata.test.js`).
2. **Lost / rolled-back PNG saves.** `pngExported` had one overwritable callback slot.
   Fix: the bridge keeps one request in flight per result type
   (`SerialRequestChannel`); `PngSceneDocument` merges queued saves into the newest.
   Requests carry an id the page echoes back and time out after 60 s, so a page that
   never answers cannot block later saves, and a late answer is dropped.
3. **External changes overwritten.** The canvas was read once.
   Fix: a VFS listener reloads the canvas on changes not made by the editor
   (`OwnWriteTracker`). With unsaved edits the user is asked: Load from Disk or Keep
   My Drawing. Nothing is lost without the user choosing it.
4. **Bridge calls before React mounted.** `loadEnd` does not guarantee
   `window.__excalidraw*__` exist (React 19 renders later).
   Fix: the page posts `ready`; the editor loads only then (plus a probe for a page
   that was ready earlier). `.excalidraw` autosave arms only after the page acks
   `sceneLoaded` — TLC showed arming on `ready` alone still lets an autosave run
   before the queued load.
5. **Modified flag cleared by an older save.**
   Fix: cleared only if the saved scene is still the latest.
6. **Misrouted exports.** `exportResult` had one overwritable slot.
   Fix: same serialized channel as (2); the web app now answers every export, with an
   `error` on failure, and a failed export writes nothing.

TLA+ has no clock, so a trace shows that an ordering is *possible*, not that it is
likely. The JS side of the bridge (`excalidraw-bundle/src/bridge.js`) is covered by
Vitest (`npm test`, also run by `./gradlew test`).
