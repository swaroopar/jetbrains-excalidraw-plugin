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
(* Fixed = TRUE : no unsaved edits -> reload the canvas from disk.         *)
(*   Unsaved edits (save pending) -> ask the user:                         *)
(*     "disk": reload, drop the pending write                              *)
(*     "mine": keep the canvas and write it now (overwrites the change).   *)
(*   Nothing is lost without the user choosing it.                         *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS Fixed

VARIABLES disk, canvas, timer, extDone, userDone, choice

vars == <<disk, canvas, timer, extDone, userDone, choice>>

Init ==
    /\ disk = {"orig"}
    /\ canvas = {"orig"}          \* loaded once the page is ready
    /\ timer = FALSE
    /\ extDone = FALSE
    /\ userDone = FALSE
    /\ choice = "none"            \* the user's answer to the conflict prompt

\* Another writer adds element "ext" to the file on disk.
ExternalWrite ==
    /\ ~extDone
    /\ extDone' = TRUE
    /\ IF ~Fixed
         THEN /\ disk' = disk \cup {"ext"}
              /\ UNCHANGED <<canvas, timer, choice>>
         ELSE IF ~timer
           THEN /\ disk' = disk \cup {"ext"}
                /\ canvas' = disk'                 \* silent reload
                /\ UNCHANGED <<timer, choice>>
           ELSE \E c \in {"disk", "mine"} :       \* unsaved edits: ask
                /\ choice' = c
                /\ IF c = "disk"
                     THEN /\ disk' = disk \cup {"ext"}
                          /\ canvas' = disk'       \* reload
                          /\ timer' = FALSE        \* drop the pending write
                     ELSE /\ disk' = canvas        \* write my drawing now
                          /\ timer' = FALSE
                          /\ UNCHANGED canvas
    /\ UNCHANGED userDone

\* The user draws element "user" on the canvas.
Edit ==
    /\ ~userDone
    /\ userDone' = TRUE
    /\ canvas' = canvas \cup {"user"}
    /\ timer' = TRUE
    /\ UNCHANGED <<disk, extDone, choice>>

\* Debounced autosave writes the whole canvas scene over the file.
Fire ==
    /\ timer
    /\ timer' = FALSE
    /\ disk' = canvas
    /\ UNCHANGED <<canvas, extDone, userDone, choice>>

Next == ExternalWrite \/ Edit \/ Fire

Spec == Init /\ [][Next]_vars

\* An external change is only overwritten if the user chose "keep my drawing".
ExternalKept == (extDone /\ choice # "mine") => "ext" \in disk

\* The user's edit reaches the file once autosave settles, unless the user chose
\* "load from disk".
UserKept == (userDone /\ ~timer /\ choice # "disk") => "user" \in disk
=============================================================================
