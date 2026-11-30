--------------------------- MODULE ExternalChange ---------------------------
(***************************************************************************)
(* The file changes outside the canvas while the editor is open            *)
(* (git checkout/pull, another tool).                                      *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   JsonSceneDocument / PngSceneDocument load + save                      *)
(*   AutosaveController debounce (500 ms)                                  *)
(*   ExcalidrawFileEditor.onExternalFileChange (VFS listener; own writes   *)
(*     are told apart by OwnWriteTracker)                                  *)
(*                                                                         *)
(* A scene is abstracted to the set of element ids it contains.            *)
(* Fixed = FALSE: nothing reloads the canvas (code before the fix).        *)
(* Fixed = TRUE : reload the canvas from disk and drop the pending write   *)
(*   -- the external version wins, like an IDE text editor without         *)
(*   unsaved changes. An edit made less than one debounce before the       *)
(*   external change is lost; that trade-off is stated in UserKept.        *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS Fixed

VARIABLES disk, canvas, timer, extDone, userDone, userAfterExt

vars == <<disk, canvas, timer, extDone, userDone, userAfterExt>>

Init ==
    /\ disk = {"orig"}
    /\ canvas = {"orig"}          \* loaded once the page is ready
    /\ timer = FALSE
    /\ extDone = FALSE
    /\ userDone = FALSE
    /\ userAfterExt = FALSE

\* Another writer adds element "ext" to the file on disk.
ExternalWrite ==
    /\ ~extDone
    /\ extDone' = TRUE
    /\ disk' = disk \cup {"ext"}
    /\ IF Fixed
         THEN /\ canvas' = disk'       \* reload
              /\ timer' = FALSE        \* AutosaveController.reset drops the pending write
         ELSE UNCHANGED <<canvas, timer>>
    /\ userAfterExt' = FALSE
    /\ UNCHANGED userDone

\* The user draws element "user" on the canvas.
Edit ==
    /\ ~userDone
    /\ userDone' = TRUE
    /\ userAfterExt' = TRUE
    /\ canvas' = canvas \cup {"user"}
    /\ timer' = TRUE
    /\ UNCHANGED <<disk, extDone>>

\* Debounced autosave writes the whole canvas scene over the file.
Fire ==
    /\ timer
    /\ timer' = FALSE
    /\ disk' = canvas
    /\ UNCHANGED <<canvas, extDone, userDone, userAfterExt>>

Next == ExternalWrite \/ Edit \/ Fire

Spec == Init /\ [][Next]_vars

\* An external change is never silently overwritten by autosave.
ExternalKept == extDone => "ext" \in disk

\* An edit made after the last external change reaches the file once autosave settles.
UserKept == (userDone /\ userAfterExt /\ ~timer) => "user" \in disk
=============================================================================
