---- MODULE SingleFlightContract ----
EXTENDS Naturals

\* Reusable public contract for single-flight async operations (e.g. quote submission, sign-out):
\* - inFlight: TRUE while an async effect is running.
\* - completions: total number of times the operation completed.
VARIABLES inFlight, completions

ContractInit ==
  /\ inFlight = FALSE
  /\ completions = 0

CanStart == ~inFlight /\ completions = 0

Start ==
  /\ CanStart
  /\ inFlight' = TRUE
  /\ UNCHANGED completions

Complete ==
  /\ inFlight = TRUE
  /\ inFlight' = FALSE
  /\ completions' = completions + 1

Cancel ==
  /\ inFlight = TRUE
  /\ inFlight' = FALSE
  /\ UNCHANGED completions

AtMostOneCompletion == completions <= 1
NeverInFlightAfterCompletion == completions > 0 => ~inFlight
====
