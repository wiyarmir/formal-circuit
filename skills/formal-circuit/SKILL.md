---
name: formal-circuit
description: "Write and review bounded Circuit presenter model checks, Arrow Raise finite-state proofs, rewrite equivalence checks, and TLA+ contract/trace verifications using es.wiyarmir.circuit:formal-circuit."
---

# Using `formal-circuit`

Describe every passing check as **checked at bounds**. Name the property, the declared actions or finite input domain, the observation point, and what remains outside the model (FIFO single-threaded scheduling, real threads, wall-clock delays, external I/O, unmodeled actions; for Level B, the Compose shell and effect interpreter). Never claim unrestricted correctness.

## Choose the right level

| Level | API | Use when |
| --- | --- | --- |
| **A — Bounded real code** | `CircuitModelChecker`, `SuspendModelChecker` | Checking a real Slack Circuit `Presenter` or `suspend` use case across every ordering of 2–7 declared actions under single-threaded FIFO dispatch (flows, deferred calls, taps, `leaveScreen`). |
| **B — Exhaustive finite-state core** | `CoreModelChecker`, `checkEquivalence` | Exhaustively checking all reachable states, rejections (`Either.Left`), emitted effects, weak-fairness `leadsTo` liveness, or observational equivalence of a rewrite on a pure Arrow `Raise` reducer (excluding the Compose shell and effect interpreter). |
| **C — Protocol & trace conformance** | `:formal-circuit-tla` (`TlcRunner`, `verifyContract`, `validateRecords`, `recordCoreTrace`) | Checking a TLA+ protocol spec against bundled contracts (`CircuitPresenterContract`, `SingleFlightContract`) with a 3-part `pristine` / `fault` / `witness` verdict, or validating Kotlin reducer traces against a `.tla` spec. |

## Writing a sound Level A check (`CircuitModelChecker` / `SuspendModelChecker`)

1. Put all mutable fakes in a fresh per-run `Env`:
   - Use `DeferredCall<E, A>` for Arrow `Either`-returning suspend calls (`call.await()`, `call.succeed(v)`, `call.fail(e)`).
   - Use `RecordingNavigator` instead of channel-backed `FakeNavigator` so navigation never blocks or fails on unconsumed events.
   - Use `.action("Tap", repeat = 2) { ... }` for double-taps/retries.
   - For `CircuitModelChecker`, use `.leaveScreen { it.leftScreen = true }` to test disposal and post-leave stale callbacks.
2. **Prevent vacuous passes:** assert per-ordering outcomes in `.eventually(...)` (e.g., `1` navigation when both tap and rates complete while active, `0` otherwise) — never rely solely on a `forEach` over an empty list.
3. Call `.check().assertPassed()` (fails on both property violations and `maxRuns` truncation).
4. Pair every new invariant with a broken-variant check or negative control showing it can fail.

## Writing a sound Level B check (`CoreModelChecker` / `checkEquivalence`)

1. Keep `State` and `Effect` immutable value types (`data class` / `enum` / `sealed`) with no lambdas.
2. Express guards with Arrow `Raise<Rejection>` (`ensure`, `ensureNotNull`). Use `onStep` to verify rejections and emitted effects before state deduplication.
3. For temporal progress (`leadsTo`), declare explicit weak-fairness assumptions (`fair`) for every transition the environment must eventually complete.
4. For refactors/rewrites, run `checkEquivalence(reference, candidate, ...)` to compare initial observations, rejections, effects, and next observations across all reachable state pairs.
5. Call `.assertExhausted()` / `.assertEquivalent()` or compose results with `.toEither().bind()` inside Arrow `either { ... }`. Treat `Inconclusive` as a failure, never a pass.

## Writing a sound Level C check (`:formal-circuit-tla`)

1. `INSTANCE CircuitPresenterContract` and/or `SingleFlightContract` (automatically staged onto TLC's `-DTLA-Library` path).
2. Always run a 3-part verdict via `runner.verifyContract(pristineSpec, pristineCfg, faultSpec, faultCfg, witnessCfg = witnessCfg, expectedFaultProperty = "Safety", expectedWitnessInvariant = "NeverNavigated")`:
   - `pristine` passes TLC;
   - `fault` violates `expectedFaultProperty` (non-deadlock; proves the invariant is not vacuous);
   - `witness` violates `expectedWitnessInvariant` (non-deadlock; pinning the exact invariant name prevents an unrelated violation from qualifying).
3. Bridge Kotlin Arrow `Raise` traces directly via `recordCoreTrace(...)` + `runner.validateRecords(...)`, and pair every accepted trace with an impossible/buggy trace that TLC rejects.
