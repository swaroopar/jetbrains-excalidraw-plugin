---------------------------- MODULE ExportSlot ----------------------------
(***************************************************************************)
(* Export to SVG / PNG (editor context menu) with overlapping requests.    *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   ExcalidrawExporter.export -> bridge.registerExportResultCallback      *)
(*     (ONE OneShotCallback slot, overwritten by each new export)          *)
(*   bridge.requestExport -> index.jsx __excalidrawExport__ (async render) *)
(*   exportResult carries only {format, data}, no request id.              *)
(*                                                                         *)
(* Fixed = TRUE models "request id in the message, one callback per id".   *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS Fixed

Targets == {"a.svg", "b.png"}
Fmt(t) == IF t = "a.svg" THEN "svg" ELSE "png"
None == "none"

VARIABLES slot, inflight, requested, files

vars == <<slot, inflight, requested, files>>

Init ==
    /\ slot = None
    /\ inflight = {}
    /\ requested = {}
    /\ files = [t \in Targets |-> None]

\* User picks target t in the file chooser; export is requested.
Export(t) ==
    /\ t \notin requested
    /\ requested' = requested \cup {t}
    /\ inflight' = inflight \cup {t}
    /\ slot' = IF Fixed THEN slot ELSE t
    /\ UNCHANGED files

\* JS finishes the export that was requested for target r (any order).
Respond(r) ==
    /\ r \in inflight
    /\ inflight' = inflight \ {r}
    /\ IF Fixed
         THEN /\ files' = [files EXCEPT ![r] = Fmt(r)]
              /\ UNCHANGED slot
         ELSE IF slot # None
                THEN /\ files' = [files EXCEPT ![slot] = Fmt(r)]
                     /\ slot' = None
                ELSE UNCHANGED <<files, slot>>
    /\ UNCHANGED requested

Next == \E t \in Targets : Export(t) \/ Respond(t)

Spec == Init /\ [][Next]_vars

\* A file never receives another export's content (e.g. SVG text in b.png).
RightContent == \A t \in Targets : files[t] \in {None, Fmt(t)}

\* Every finished export is written somewhere.
AllWritten == (inflight = {}) => \A t \in requested : files[t] # None
=============================================================================
