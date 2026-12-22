---- MODULE SignOutStore ----
EXTENDS Naturals

VARIABLES stored, signingOut, signedOut, refreshActive, clearWaiting

vars == <<stored, signingOut, signedOut, refreshActive, clearWaiting>>

Init ==
  /\ stored = "token-1"
  /\ signingOut = FALSE
  /\ signedOut = FALSE
  /\ refreshActive = FALSE
  /\ clearWaiting = FALSE

StartRefresh ==
  /\ ~signingOut
  /\ ~refreshActive
  /\ refreshActive' = TRUE
  /\ UNCHANGED <<stored, signingOut, signedOut, clearWaiting>>

BeginSignOut ==
  /\ ~signingOut
  /\ ~signedOut
  /\ signingOut' = TRUE
  /\ clearWaiting' = TRUE
  /\ UNCHANGED <<stored, signedOut, refreshActive>>

HttpReplies ==
  /\ refreshActive
  /\ refreshActive' = FALSE
  /\ stored' = "token-2"
  /\ UNCHANGED <<signingOut, signedOut, clearWaiting>>

FinishClear ==
  /\ clearWaiting
  /\ ~refreshActive
  /\ stored' = "none"
  /\ clearWaiting' = FALSE
  /\ signedOut' = TRUE
  /\ UNCHANGED <<signingOut, refreshActive>>

Stutter == UNCHANGED vars

Next ==
  \/ StartRefresh
  \/ BeginSignOut
  \/ HttpReplies
  \/ FinishClear
  \/ Stutter

Spec == Init /\ [][Next]_vars /\ WF_vars(HttpReplies) /\ WF_vars(FinishClear)

NoCredentialsAfterSignOut ==
  signedOut => stored = "none"

SignOutCompletes ==
  signingOut ~> signedOut
====
