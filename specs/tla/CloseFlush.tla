---------------------------- MODULE CloseFlush ----------------------------
(***************************************************************************)
(* Closing the editor while a debounced autosave is still pending.         *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   AutosaveController.scheduleWrite / dispose  (500 ms debounce)         *)
(*   AlarmScheduler.cancel                       (drops the pending write) *)
(*   ExcalidrawFileEditor.dispose                (no flush today)          *)
(*                                                                         *)
(* Fixed = TRUE models "flush the pending write in dispose()" (for .png    *)
(* this needs the JS round-trip before the browser is disposed).           *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS MaxEdits, Fixed

VARIABLES canvas, disk, timer, closed, edits

vars == <<canvas, disk, timer, closed, edits>>

TypeOK == canvas \in 0..MaxEdits /\ disk \in 0..MaxEdits

Init ==
    /\ canvas = 0 /\ disk = 0
    /\ timer = FALSE /\ closed = FALSE /\ edits = 0

Edit ==
    /\ ~closed
    /\ edits < MaxEdits
    /\ edits' = edits + 1
    /\ canvas' = edits + 1
    /\ timer' = TRUE
    /\ UNCHANGED <<disk, closed>>

Fire ==
    /\ timer /\ ~closed
    /\ disk' = canvas
    /\ timer' = FALSE
    /\ UNCHANGED <<canvas, closed, edits>>

\* User closes the tab / IDE exits -> editor.dispose -> autosave.dispose.
Close ==
    /\ ~closed
    /\ closed' = TRUE
    /\ timer' = FALSE
    /\ disk' = IF Fixed /\ timer THEN canvas ELSE disk
    /\ UNCHANGED <<canvas, edits>>

Next == Edit \/ Fire \/ Close

Spec == Init /\ [][Next]_vars

\* After the editor is closed, the file holds the last thing the user drew.
NoLossOnClose == closed => disk = canvas
=============================================================================
