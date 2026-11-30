----------------------------- MODULE ThemeSync -----------------------------
(***************************************************************************)
(* IDE theme -> canvas theme.                                              *)
(*                                                                         *)
(* Code mapped:                                                            *)
(*   ExcalidrawThemeController (LafManager listener, isReady guard,       *)
(*     pushCurrentTheme at loadEnd)                                        *)
(*   bridge.sendThemeUpdate -> executeJavaScript (FIFO per browser)        *)
(*   index.jsx: themeRef + onChange "self-healing theme guard" against     *)
(*     Excalidraw's internal reset to "light"                              *)
(*                                                                         *)
(* Like LoadRace, the push at loadEnd may run before React has defined     *)
(* window.__excalidrawSetTheme__; Fixed = TRUE models waiting for ready.   *)
(***************************************************************************)
EXTENDS Naturals, Sequences

CONSTANTS MaxLafChanges, Fixed

Other(t) == IF t = "light" THEN "dark" ELSE "light"

VARIABLES ideTheme, pageTheme, themeRef, apiReady, ready, queue, changes, resets

vars == <<ideTheme, pageTheme, themeRef, apiReady, ready, queue, changes, resets>>

Init ==
    /\ ideTheme \in {"light", "dark"}
    \* startUrlWithTheme(): ?theme= is computed from the IDE theme at navigation
    /\ pageTheme = ideTheme
    /\ themeRef = ideTheme
    /\ apiReady = FALSE
    /\ ready = FALSE              \* ThemeController.isReady (set at loadEnd)
    /\ queue = <<>>               \* pending executeJavaScript calls
    /\ changes = 0
    /\ resets = 0

Mount ==
    /\ ~apiReady
    /\ apiReady' = TRUE
    /\ UNCHANGED <<ideTheme, pageTheme, themeRef, ready, queue, changes, resets>>

\* User switches the IDE Look and Feel.
LafChange ==
    /\ changes < MaxLafChanges
    /\ changes' = changes + 1
    /\ ideTheme' = Other(ideTheme)
    /\ queue' = IF ready THEN Append(queue, ideTheme') ELSE queue
    /\ UNCHANGED <<pageTheme, themeRef, apiReady, ready, resets>>

\* loadEnd: mark ready and push the current theme.
LoadEnd ==
    /\ ~ready
    /\ ready' = TRUE
    /\ queue' = Append(queue, ideTheme)
    /\ UNCHANGED <<ideTheme, pageTheme, themeRef, apiReady, changes, resets>>

\* Renderer runs window.__excalidrawSetTheme__(t). Dropped if not defined yet.
RunJs ==
    /\ queue # <<>>
    /\ Fixed => apiReady
    /\ queue' = Tail(queue)
    /\ IF apiReady
         THEN /\ themeRef' = Head(queue)
              /\ pageTheme' = Head(queue)
         ELSE UNCHANGED <<themeRef, pageTheme>>
    /\ UNCHANGED <<ideTheme, apiReady, ready, changes, resets>>

\* Excalidraw's internal restore resets appState.theme to "light".
InternalReset ==
    /\ apiReady
    /\ resets < 1
    /\ resets' = resets + 1
    /\ pageTheme' = "light"
    /\ UNCHANGED <<ideTheme, themeRef, apiReady, ready, queue, changes>>

\* onChange guard re-asserts themeRef.
Heal ==
    /\ apiReady
    /\ pageTheme # themeRef
    /\ pageTheme' = themeRef
    /\ UNCHANGED <<ideTheme, themeRef, apiReady, ready, queue, changes, resets>>

Next == Mount \/ LafChange \/ LoadEnd \/ RunJs \/ InternalReset \/ Heal

Spec == Init /\ [][Next]_vars
        /\ WF_vars(Mount) /\ WF_vars(LoadEnd) /\ WF_vars(RunJs) /\ WF_vars(Heal)

TypeOK == pageTheme \in {"light", "dark"} /\ themeRef \in {"light", "dark"}

\* The canvas eventually (and from then on) shows the IDE's theme.
EventuallyInSync == <>[](pageTheme = ideTheme)
=============================================================================
