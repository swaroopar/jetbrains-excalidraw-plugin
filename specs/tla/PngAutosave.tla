---------------------------- MODULE PngAutosave ----------------------------
(***************************************************************************)
(* Autosave of a scene-embedded .excalidraw.png file.                      *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   PngSceneDocument.load/save   (extracted gate, one-shot callback)      *)
(*   AutosaveController           (debounce timer, modified flag)          *)
(*   ExcalidrawJsBridge.OneShotCallback  (ONE slot for pngExported)        *)
(*   index.jsx __excalidrawLoadPng__ / __excalidrawExportPng__             *)
(*                                                                         *)
(* Scene content is abstracted to a version number. 0 = what is on disk   *)
(* when the editor opens; every user edit makes a new, higher version.     *)
(* Stale (-1) = canvas content unrelated to this file (blank canvas).      *)
(*                                                                         *)
(* Fixed = FALSE models the code as it is today.                           *)
(* Fixed = TRUE  models the proposed fixes:                                *)
(*   - JS waits for the Excalidraw API before handling __excalidrawLoadPng__*)
(*   - one callback per export request (request id), stale results dropped *)
(*   - modified := FALSE only if the saved version is the current canvas   *)
(***************************************************************************)
EXTENDS Integers, FiniteSets

CONSTANTS MaxEdits, Fixed

VARIABLES
    loadEnd,        \* JCEF onLoadEnd has fired
    apiReady,       \* React mounted: window.__excalidraw*__ + Excalidraw API exist
    extractPending, \* __excalidrawLoadPng__ call queued in the renderer
    extracted,      \* PngSceneDocument.extracted (also arms AutosaveController)
    canvas,         \* scene version shown on the canvas
    disk,           \* scene version embedded in the file on disk
    modified,       \* AutosaveController.isModified
    timer,          \* debounced write pending (Alarm)
    slot,           \* OneShotCallback for pngExported is set
    inflight,       \* versions currently rendering in JS (may finish in any order)
    edits

vars == <<loadEnd, apiReady, extractPending, extracted, canvas, disk,
          modified, timer, slot, inflight, edits>>

Stale == -1
Versions == {Stale} \cup (0..MaxEdits)

TypeOK ==
    /\ canvas \in Versions /\ disk \in Versions
    /\ inflight \subseteq Versions
    /\ edits \in 0..MaxEdits

Init ==
    /\ loadEnd = FALSE
    /\ apiReady = FALSE
    /\ extractPending = FALSE
    /\ extracted = FALSE
    /\ canvas = Stale
    /\ disk = 0
    /\ modified = FALSE
    /\ timer = FALSE
    /\ slot = FALSE
    /\ inflight = {}
    /\ edits = 0

\* React finishes mounting Excalidraw (useEffect defines window.__excalidraw*__).
Mount ==
    /\ ~apiReady
    /\ apiReady' = TRUE
    /\ UNCHANGED <<loadEnd, extractPending, extracted, canvas, disk, modified,
                   timer, slot, inflight, edits>>

\* onLoadEnd -> PngSceneDocument.load -> bridge.requestPngExtract (async JS call).
LoadEnd ==
    /\ ~loadEnd
    /\ loadEnd' = TRUE
    /\ extractPending' = TRUE
    /\ UNCHANGED <<apiReady, extracted, canvas, disk, modified, timer, slot,
                   inflight, edits>>

\* The renderer runs window.__excalidrawLoadPng__(dataUrl).
\* Today: if the API is not ready the call is a silent no-op (or a TypeError if
\* the function is not defined yet) and pngExtracted is never posted.
RunExtractJs ==
    /\ extractPending
    /\ Fixed => apiReady
    /\ extractPending' = FALSE
    /\ IF apiReady
         THEN /\ extracted' = TRUE
              /\ canvas' = disk
         ELSE UNCHANGED <<extracted, canvas>>
    /\ UNCHANGED <<loadEnd, apiReady, disk, modified, timer, slot, inflight, edits>>

\* The user draws. onSceneChanged is dropped until the controller is armed.
Edit ==
    /\ apiReady
    /\ edits < MaxEdits
    /\ edits' = edits + 1
    /\ canvas' = edits + 1
    /\ IF extracted
         THEN /\ modified' = TRUE
              /\ timer' = TRUE
         ELSE UNCHANGED <<modified, timer>>
    /\ UNCHANGED <<loadEnd, apiReady, extractPending, extracted, disk, slot, inflight>>

\* The debounce Alarm fires -> PngSceneDocument.save.
\* Not extracted -> SceneSaveResult.Skipped (the PR #20 gate).
\* Otherwise: registerPngExportedCallback (overwrites the single slot) and
\* requestPngExport(currentScene).
Fire ==
    /\ timer
    /\ timer' = FALSE
    /\ IF extracted
         THEN /\ slot' = TRUE
              /\ inflight' = inflight \cup {canvas}
         ELSE UNCHANGED <<slot, inflight>>
    /\ UNCHANGED <<loadEnd, apiReady, extractPending, extracted, canvas, disk,
                   modified, edits>>

\* JS finishes rendering version v and posts pngExported.
Respond(v) ==
    /\ v \in inflight
    /\ inflight' = inflight \ {v}
    /\ IF Fixed
         THEN \* per-request callback; never write an older version over a newer one
              /\ disk' = IF v > disk THEN v ELSE disk
              /\ modified' = (canvas # disk')
              /\ UNCHANGED slot
         ELSE IF slot
                THEN \* whichever callback is in the slot writes this result
                     /\ disk' = v
                     /\ slot' = FALSE
                     /\ modified' = FALSE
                ELSE \* slot already consumed -> result silently dropped
                     UNCHANGED <<disk, slot, modified>>
    /\ UNCHANGED <<loadEnd, apiReady, extractPending, extracted, canvas, timer, edits>>

Next ==
    \/ Mount \/ LoadEnd \/ RunExtractJs \/ Edit \/ Fire
    \/ \E v \in Versions : Respond(v)

Fairness ==
    /\ WF_vars(Mount) /\ WF_vars(LoadEnd) /\ WF_vars(RunExtractJs)
    /\ WF_vars(Fire) /\ WF_vars(\E v \in Versions : Respond(v))

Spec == Init /\ [][Next]_vars /\ Fairness

-----------------------------------------------------------------------------
(* Properties *)

\* PR #20: an unrelated (blank) canvas is never written into the file.
NeverWriteStale == disk # Stale

\* When nothing is pending, the file holds what the user sees.
QuiescentSaved ==
    (extracted /\ ~timer /\ inflight = {}) => disk = canvas

\* The IDE "modified" flag never says "saved" while the file is behind.
ModifiedHonest ==
    (extracted /\ ~modified) => disk = canvas

\* The file never goes back to an older version.
NoRollback == [][disk' >= disk]_vars

\* The embedded scene is eventually extracted (otherwise every save is Skipped
\* and all edits are silently never written).
EventuallyExtracted == <>extracted
=============================================================================
