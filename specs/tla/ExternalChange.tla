--------------------------- MODULE ExternalChange ---------------------------
(***************************************************************************)
(* The file changes outside the canvas while the editor is open            *)
(* (git checkout/pull, another tool, the same file open as text).          *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   JsonSceneDocument.load  (reads once at loadEnd)                       *)
(*   JsonSceneDocument.save -> writeScene -> Document.setText(whole scene) *)
(*   No Document/VFS listener reloads the canvas today.                    *)
(*                                                                         *)
(* A scene is abstracted to the set of element ids it contains.            *)
(* Fixed = TRUE models "reload/merge the canvas on an external change".    *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS Fixed

VARIABLES disk, canvas, timer, extDone, userDone

vars == <<disk, canvas, timer, extDone, userDone>>

Init ==
    /\ disk = {"orig"}
    /\ canvas = {"orig"}          \* loaded at loadEnd
    /\ timer = FALSE
    /\ extDone = FALSE
    /\ userDone = FALSE

\* Another writer adds element "ext" to the file on disk.
ExternalWrite ==
    /\ ~extDone
    /\ extDone' = TRUE
    /\ disk' = disk \cup {"ext"}
    /\ canvas' = IF Fixed THEN canvas \cup {"ext"} ELSE canvas
    /\ UNCHANGED <<timer, userDone>>

\* The user draws element "user" on the canvas.
Edit ==
    /\ ~userDone
    /\ userDone' = TRUE
    /\ canvas' = canvas \cup {"user"}
    /\ timer' = TRUE
    /\ UNCHANGED <<disk, extDone>>

\* Debounced autosave writes the whole canvas scene over the file.
Fire ==
    /\ timer
    /\ timer' = FALSE
    /\ disk' = canvas
    /\ UNCHANGED <<canvas, extDone, userDone>>

Next == ExternalWrite \/ Edit \/ Fire

Spec == Init /\ [][Next]_vars

\* An external change is never silently overwritten by autosave.
ExternalKept == extDone => "ext" \in disk

\* The user's own edit reaches the file once autosave settles.
UserKept == (userDone /\ ~timer) => "user" \in disk
=============================================================================
