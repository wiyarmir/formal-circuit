---- MODULE SessionLogoutContract ----
\* Reusable TLA+ contract operators for session sign-out racing against in-flight
\* token refresh or background credential writes.

\* Once a user has signed out, no active session token may be present.
NoCredentialsAfterSignOut(signedOut, hasToken) ==
  signedOut => ~hasToken

\* Generation-guarded write permission: an in-flight refresh may commit credentials
\* only if the user is still signed in and the session generation has not advanced.
RefreshWritePermitted(signedOut, startedGen, currentGen) ==
  ~signedOut /\ startedGen = currentGen
====
