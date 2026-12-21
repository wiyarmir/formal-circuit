---- MODULE CircuitPresenterContract ----
EXTENDS Naturals

\* Reusable public contract for a Slack Circuit presenter lifecycle:
\* - active: TRUE while the presenter composition is mounted; FALSE after LeaveScreen.
\* - navCount: total number of navigation events emitted by the presenter.
\* - navigatedAfterLeave: TRUE if any navigation occurred while ~active.
VARIABLES active, navCount, navigatedAfterLeave

ContractInit ==
  /\ active = TRUE
  /\ navCount = 0
  /\ navigatedAfterLeave = FALSE

\* Callers invoke CanNavigate before emitting a navigation effect.
CanNavigate == active

\* Record a navigation attempt (updates navigatedAfterLeave if called while inactive).
RecordNavigation ==
  /\ navCount' = navCount + 1
  /\ navigatedAfterLeave' = (navigatedAfterLeave \/ ~active)
  /\ UNCHANGED active

\* Dispose the presenter (equivalent to CircuitModelChecker.leaveScreen).
Dispose ==
  /\ active = TRUE
  /\ active' = FALSE
  /\ UNCHANGED <<navCount, navigatedAfterLeave>>

NoNavigateAfterLeave == ~navigatedAfterLeave
AtMostOneNavigation == navCount <= 1
====
