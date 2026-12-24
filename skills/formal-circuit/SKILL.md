---
name: formal-circuit
description: "Write and review bounded Circuit presenter model checks, Arrow Raise/Either finite-state proofs, rewrite equivalence checks, and TLA+ contract/trace verifications using es.wiyarmir.circuit:formal-circuit."
---

# Using `formal-circuit`

Describe every passing check as **checked at bounds**. Name the property, the declared actions or finite input domain, the observation point, and what remains outside the model (FIFO single-threaded scheduling, real threads, wall-clock delays, external I/O, unmodeled actions; for Level B, the Compose shell and effect interpreter). Never claim unrestricted correctness.

## Choose the right level

| Level | API | Use when |
| --- | --- | --- |
| **A — Bounded real code** | `CircuitModelChecker`, `SuspendModelChecker` | Checking a real Slack Circuit `Presenter` or `suspend` use case across every ordering of 2–7 declared actions under single-threaded FIFO dispatch (flows, `DeferredCall`, taps, `enabledWhen` guards, `.setup` suspend seeding, `advanceTime` virtual clock, `recreateScreen` config changes with real `rememberRetained` + `rememberSaveable`, `processDeath`, `provideLocals`, `forPresenterWithDispatcher`, `leaveScreen`, `.cover(...)` witnesses, `.continueOnViolation`, `.formatState`, `.refines(coreSpec)` stuttering refinement). |
| **B — Exhaustive finite-state core** | `CoreModelChecker` (`forReducer`, `forEither`), `checkEquivalence` | Exhaustively checking all reachable states, rejections (`Either.Left` via `onStep`/`onRejected`), emitted effects, weak-fairness `leadsTo` liveness, or observational equivalence of a rewrite on a pure Arrow `Raise`/`Either` reducer (excluding the Compose shell and effect interpreter). |
| **C — Protocol & trace conformance** | `:formal-circuit-tla` (`TlcRunner`, `verifyContract`, `validateRecords`, `recordCoreTrace`) | Checking a TLA+ protocol spec against bundled contracts (`CircuitPresenterContract`, `SingleFlightContract`, `StaleQuoteContract`, `SessionLogoutContract`) with a 3-part `pristine` / `fault` / `witness` verdict and typed `TlcTraceState` counterexamples, or validating Kotlin reducer traces against a `.tla` spec. |

## Writing a sound Level A check (`CircuitModelChecker` / `SuspendModelChecker`)

1. Put all mutable fakes in a fresh per-run `Env`:
   - Use `DeferredCall<E, A>` for Arrow `Either`-returning suspend calls (`call.await()`, `call.succeed(v)`, `call.fail(e)`).
   - Use `RecordingNavigator` instead of channel-backed `FakeNavigator` so navigation never blocks or fails on unconsumed events. On `0.6.0-SNAPSHOT`, inspect ordered `navigator.events` and use `RecordingEventSink<E>()` as a callable fake with its own `.events` log.
   - Use `enabledWhen = { env, state -> ... }` on reply/follow-up actions so unreachable orderings are skipped (e.g. replying only after `call.invocations > 0`).
   - Use `.action("Tap", repeat = 2) { ... }` for double-taps/retries.
   - Use `.advanceTime("Expire", 30.seconds)` for deterministic `delay()` / `withTimeout()` interleavings (whole-millisecond precision; incompatible with `fingerprint`).
   - Use `.setup { env -> ... }` for suspending initialization (e.g. seeding a repository) on the checker's stepped dispatcher without `runBlocking`.
   - Use `.formatState { ... }` to format `Env` or large presenter `State` concisely in counterexamples (default truncates at 500 chars).
   - Use `.continueOnViolation(maxViolations)` when you want the shortest failure per distinct violated property in `Violated.allFailures` instead of stopping at the first violation.
   - For `CircuitModelChecker`:
     - On `0.6.0-SNAPSHOT`, use `.actionOnState<Ready>("Tap", maxFirings = 2) { _, state -> ... }` in place of state casts and subtype guards.
     - Use `.recreateScreen { env, state -> ... }` (or `{ env -> ... }`) to simulate configuration changes (`rememberRetained` and `rememberSaveable` survive while plain `remember` resets and `LaunchedEffect` restarts).
     - Use `.processDeath { env, state -> ... }` to simulate Android process death (`rememberSaveable` survives while `rememberRetained` and plain `remember` reset).
     - Use `.provideLocals { listOf(LocalLifecycleOwner provides it.owner) }` for presenters using `LifecycleStartEffect` or custom `CompositionLocal`s (do not override managed `LocalRetainedStateRegistry` or `LocalSaveableStateRegistry`).
     - Use `CircuitModelChecker.forPresenterWithDispatcher(::Env, ::presenter)` when a presenter injects an IO `CoroutineDispatcher` or external `CoroutineScope` that should run on the checker's virtual clock.
     - Use `.leaveScreen { it.leftScreen = true }` to test permanent disposal and post-leave stale callbacks. On `0.6.0-SNAPSHOT`, add `.assertNoNavigationAfterLeave { it.navigator }` to catch navigation during cancellation or in later modeled steps.
2. **Prevent vacuous passes:** declare `.cover("reached confirmation") { env, state -> ... }` and `.requireAllActionsFired()` (both return `ExplorationResult.Uncovered` if unreached/unfired; `Passed.actionCounts` reports per-action counts), and assert per-ordering outcomes in `.eventually(...)`. Use `.failOnPendingTimers()` (and `.failOnPendingActions()` on `SuspendModelChecker`) to catch forgotten `advanceTime` steps, leaked timers, or stranded driver jobs.
3. **Link real code to a pure spec:** attach `.refines(coreSpec) { env, state -> absState }` to enforce TLA+-style stuttering refinement on every emitted/settled state.
4. Call `.check().assertPassed()` (or `.toEither().bind()` inside Arrow `either { ... }`) — fails on `Violated`, `Truncated`, and `Uncovered`.
5. Pair every new invariant with a broken-variant check or negative control showing it can fail.

## Writing a sound Level B check (`CoreModelChecker` / `checkEquivalence`)

1. Keep `State` and `Effect` immutable value types (`data class` / `enum` / `sealed`) with no lambdas.
2. Express guards with Arrow `Raise<Rejection>` (`forReducer`) or `Either<Rejection, Transition<State, Effect>>` (`forEither`). Use `onStep` / `onRejected` to verify rejections and emitted effects before state deduplication.
3. For temporal progress (`leadsTo`), declare explicit weak-fairness assumptions (`fair`) for every transition the environment must eventually complete. Use `.deadlockFree(allowTerminal)` to catch reachable states with zero accepted transitions (also checked at the end of `replay()`).
4. For refactors/rewrites, run `checkEquivalence(reference, candidate, ...)` to compare initial observations, rejections, effects, and next observations across all reachable state pairs.
5. Call `.assertExhausted()` / `.assertEquivalent()` or compose results with `.toEither().bind()` inside Arrow `either { ... }`. Treat `Inconclusive` as a failure, never a pass.

## Writing a sound Level C check (`:formal-circuit-tla`)

1. `EXTENDS` / `INSTANCE` any of `CircuitPresenterContract`, `SingleFlightContract`, `StaleQuoteContract`, or `SessionLogoutContract` (automatically staged onto TLC's `-DTLA-Library` path).
2. Always run a 3-part verdict via `runner.verifyContract(pristineSpec, pristineCfg, faultSpec, faultCfg, witnessCfg = witnessCfg, expectedFaultProperty = "Safety", expectedWitnessInvariant = "NeverNavigated")`:
   - `pristine` passes TLC;
   - `fault` violates `expectedFaultProperty` (non-deadlock; proves the invariant is not vacuous; `fault.trace` holds the parsed `List<TlcTraceState>`);
   - `witness` violates `expectedWitnessInvariant` (non-deadlock; pinning the exact invariant name prevents an unrelated violation from qualifying).
3. Bridge Kotlin traces directly via `recordTrace(...)` + `.dedupStuttering()` (Level A) or `recordCoreTrace(...)` (Level B) into `runner.validateRecords(...)`, and pair every accepted trace with an impossible/buggy trace that TLC rejects. `verifyContract` requires explicit `expectedWitnessInvariant` and either `expectedFaultProperty` or `expectFaultLiveness = true`.
