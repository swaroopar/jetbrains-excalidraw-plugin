----------------------------- MODULE LoadRace -----------------------------
(***************************************************************************)
(* Opening a .excalidraw (JSON) file: JCEF loadEnd vs React mount.         *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   ExcalidrawFileEditor.wireLoadEndCallback -> JsonSceneDocument.load    *)
(*   bridge.loadScene -> "window.__excalidrawLoadScene__(json);"           *)
(*   index.jsx: __excalidrawLoadScene__ is defined in useEffect and        *)
(*     returns early when excalidrawAPIRef.current is null                 *)
(*   AutosaveController.awaitEcho: the first onChange after arming is the  *)
(*     baseline (not an edit); later differing onChanges schedule a write  *)
(*                                                                         *)
(* loadEnd means "document loaded"; it does not wait for React to mount.   *)
(*                                                                         *)
(* A scene is abstracted to the set of element ids it contains.            *)
(* Fixed = FALSE: load + awaitEcho at loadEnd (code before the fix).       *)
(* Fixed = TRUE : what the code does now --                               *)
(*   - load only when the page posts "ready" (React mounted, API set)      *)
(*   - awaitEcho only when JS acks "sceneLoaded" after applying the scene. *)
(*   Arming at "ready" alone still fails: two edits + autosave can run     *)
(*   before the queued loadScene executes.                                 *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS MaxEdits, Fixed

VARIABLES loadEnd, apiReady, started, loadPending, armed, baselined,
          canvas, disk, timer, edits

vars == <<loadEnd, apiReady, started, loadPending, armed, baselined,
          canvas, disk, timer, edits>>

Orig == 0   \* the element already in the file; user edits are 1..MaxEdits

Init ==
    /\ loadEnd = FALSE
    /\ apiReady = FALSE
    /\ started = FALSE
    /\ loadPending = FALSE
    /\ armed = FALSE
    /\ baselined = FALSE
    /\ canvas = {}
    /\ disk = {Orig}
    /\ timer = FALSE
    /\ edits = 0

\* The editor queues loadScene; before the fix it also armed (awaitEcho) here.
StartLoad ==
    /\ started' = TRUE
    /\ loadPending' = TRUE
    /\ armed' = ~Fixed

Mount ==
    /\ ~apiReady
    /\ apiReady' = TRUE
    /\ UNCHANGED <<loadEnd, started, loadPending, armed, baselined, canvas, disk, timer, edits>>

LoadEnd ==
    /\ ~loadEnd
    /\ loadEnd' = TRUE
    /\ IF Fixed
         THEN UNCHANGED <<started, loadPending, armed>>   \* only return channel + probe
         ELSE StartLoad
    /\ UNCHANGED <<apiReady, baselined, canvas, disk, timer, edits>>

\* Fixed only: the page posts "ready" (or answers the probe) once mounted.
PageReady ==
    /\ Fixed
    /\ loadEnd /\ apiReady /\ ~started
    /\ StartLoad
    /\ UNCHANGED <<loadEnd, apiReady, baselined, canvas, disk, timer, edits>>

\* A canvas change reaches AutosaveController.onSceneChanged.
OnChange(newCanvas) ==
    /\ canvas' = newCanvas
    /\ IF ~armed
         THEN UNCHANGED <<baselined, timer>>
         ELSE IF ~baselined
                THEN /\ baselined' = TRUE        \* echo -> baseline, not an edit
                     /\ UNCHANGED timer
                ELSE /\ timer' = (newCanvas # canvas \/ timer)
                     /\ UNCHANGED baselined

\* The renderer runs window.__excalidrawLoadScene__(json); a no-op without the API.
\* Fixed: it then posts "sceneLoaded" and Kotlin arms (awaitEcho) before the echo.
RunLoadJs ==
    /\ loadPending
    /\ loadPending' = FALSE
    /\ IF Fixed
         THEN /\ armed' = TRUE
              /\ canvas' = disk
              /\ baselined' = TRUE               \* the echo becomes the baseline
              /\ UNCHANGED timer
         ELSE /\ IF apiReady
                   THEN OnChange(disk)
                   ELSE UNCHANGED <<canvas, baselined, timer>>
              /\ UNCHANGED armed
    /\ UNCHANGED <<loadEnd, apiReady, started, disk, edits>>

Edit ==
    /\ apiReady
    /\ edits < MaxEdits
    /\ edits' = edits + 1
    /\ OnChange(canvas \cup {edits + 1})
    /\ UNCHANGED <<loadEnd, apiReady, started, loadPending, armed, disk>>

Fire ==
    /\ timer
    /\ timer' = FALSE
    /\ disk' = canvas
    /\ UNCHANGED <<loadEnd, apiReady, started, loadPending, armed, baselined, canvas, edits>>

Next == Mount \/ LoadEnd \/ PageReady \/ RunLoadJs \/ Edit \/ Fire

Spec == Init /\ [][Next]_vars

\* Opening and editing a file never drops what was already in it.
OriginalKept == Orig \in disk
=============================================================================
