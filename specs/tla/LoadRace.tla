----------------------------- MODULE LoadRace -----------------------------
(***************************************************************************)
(* Opening a .excalidraw (JSON) file: JCEF loadEnd vs React mount.         *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   ExcalidrawFileEditor.wireLoadEndCallback -> JsonSceneDocument.load    *)
(*   bridge.loadScene -> "window.__excalidrawLoadScene__(json);" (no check *)
(*     that the function exists)                                           *)
(*   index.jsx: __excalidrawLoadScene__ is defined in useEffect and        *)
(*     returns early when excalidrawAPIRef.current is null                 *)
(*   AutosaveController.awaitEcho (armed right after load)                 *)
(*                                                                         *)
(* loadEnd means "document loaded"; it does not wait for React to mount.   *)
(* If the load call runs first, the canvas stays blank, autosave is armed, *)
(* and the user's next edit writes a scene without the original elements. *)
(*                                                                         *)
(* A scene is abstracted to the set of element ids it contains.            *)
(* Fixed = TRUE models:                                                     *)
(*   - JS queues __excalidrawLoadScene__ until the Excalidraw API exists   *)
(*   - autosave is armed only when JS acks "scene loaded" (like PNG's      *)
(*     pngExtracted), not at loadEnd. Arming at loadEnd alone still fails: *)
(*     TLC finds an edit + autosave before the scene reaches the canvas.   *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS MaxEdits, Fixed

VARIABLES loadEnd, apiReady, loadPending, armed, canvas, disk, timer, edits

vars == <<loadEnd, apiReady, loadPending, armed, canvas, disk, timer, edits>>

Orig == 0   \* the element already in the file; user edits are 1..MaxEdits

Init ==
    /\ loadEnd = FALSE
    /\ apiReady = FALSE
    /\ loadPending = FALSE
    /\ armed = FALSE
    /\ canvas = {}
    /\ disk = {Orig}
    /\ timer = FALSE
    /\ edits = 0

Mount ==
    /\ ~apiReady
    /\ apiReady' = TRUE
    /\ UNCHANGED <<loadEnd, loadPending, armed, canvas, disk, timer, edits>>

\* onLoadEnd: queue loadScene, then awaitEcho() arms the controller.
LoadEnd ==
    /\ ~loadEnd
    /\ loadEnd' = TRUE
    /\ loadPending' = TRUE
    /\ armed' = ~Fixed
    /\ UNCHANGED <<apiReady, canvas, disk, timer, edits>>

\* The renderer runs window.__excalidrawLoadScene__(json).
RunLoadJs ==
    /\ loadPending
    /\ Fixed => apiReady
    /\ loadPending' = FALSE
    /\ canvas' = IF apiReady THEN disk ELSE canvas
    /\ armed' = IF Fixed THEN TRUE ELSE armed   \* "sceneLoaded" ack
    /\ UNCHANGED <<loadEnd, apiReady, disk, timer, edits>>

Edit ==
    /\ apiReady
    /\ edits < MaxEdits
    /\ edits' = edits + 1
    /\ canvas' = canvas \cup {edits + 1}
    /\ timer' = armed
    /\ UNCHANGED <<loadEnd, apiReady, loadPending, armed, disk>>

Fire ==
    /\ timer
    /\ timer' = FALSE
    /\ disk' = canvas
    /\ UNCHANGED <<loadEnd, apiReady, loadPending, armed, canvas, edits>>

Next == Mount \/ LoadEnd \/ RunLoadJs \/ Edit \/ Fire

Spec == Init /\ [][Next]_vars

\* Opening and editing a file never drops what was already in it.
OriginalKept == Orig \in disk
=============================================================================
