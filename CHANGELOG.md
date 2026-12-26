# Changelog

All notable changes to `es.wiyarmir.circuit:formal-circuit` will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.6.0] - 2026-12-26

### Added
- `NavEvent` sealed interface (`NavEvent.GoTo`, `NavEvent.Pop`, `NavEvent.ResetRoot`) and ordered `RecordingNavigator.events` timeline for checking exact navigation order across interleavings.
- `RecordingEventSink<E>` test helper for capturing emitted parent/child events in order.
- Typed `CircuitModelChecker.Builder.actionOnState<T : State>(label, ...)` helper for declaring actions that only apply to a specific sealed UI state subtype.
- `CircuitModelChecker.Builder.assertNoNavigationAfterLeave { env -> env.navigator }` helper to assert that no navigation occurs after `leaveScreen`.
- `AGENTS.md` and synced `formal-circuit` agent skill docs; automatic next `-SNAPSHOT` bump PR in `.github/workflows/release.yml`.

## [0.5.0] - 2026-12-22

### Added
- `SaveableStateRegistry` (`LocalSaveableStateRegistry`) hosting in `CircuitModelChecker` alongside `RetainedStateRegistry` so `rememberSaveable` state survives `recreateScreen`.
- `CircuitModelChecker.Builder.processDeath(label, enabledWhen, onProcessDeath)` simulating Android process death (keeps `rememberSaveable` state, drops `rememberRetained` and plain `remember` state).
- Binary-compatible `CircuitModelChecker.Builder.recreateScreen` overload whose `onRecreate` callback also receives the latest `CircuitUiState`.
- `.setup { env -> ... }` suspending setup hook on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder` running on the checker's stepped dispatcher before mount / initial invariants.
- `.formatState(...)` on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder` to customize `Failure.lastState` formatting, with default `Failure.toString()` state output capped at 500 chars.
- `.continueOnViolation(maxViolations)` on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder` returning the shortest failure per distinct violated property in `ExplorationResult.Violated.allFailures`.

### Fixed
- `SuspendModelChecker` now counts and reports `statesSeen` instead of returning `0`.
- `CircuitModelChecker` rejects overriding managed `LocalRetainedStateRegistry` or `LocalSaveableStateRegistry` via `provideLocals`.
- Updated `docs/guide.md` dependency snippets and `CHANGELOG.md` release links; `.github/workflows/snapshot.yml` skips non-SNAPSHOT release pushes cleanly.

## [0.4.0] - 2026-12-22

### Added
- `.failOnPendingTimers()` on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder` to fail complete runs that finish with an uncancelled `delay` or `withTimeout` still pending on the virtual clock (catching forgotten `advanceTime` actions or leaked timers).
- `List<TlaValue.Record>.dedupStuttering()` in `:formal-circuit-tla` for collapsing consecutive identical observations when bridging Level A `recordTrace` outputs into non-stuttering TLA+ specs.
- `CoreModelChecker.Builder.deadlockFree(allowTerminal)` to catch reachable states with zero accepted transitions (`property = "deadlock-free"`).
- `ExplorationResult.Passed.actionCounts` and `.requireAllActionsFired()` on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder` to report per-action firing counts and fail with `Uncovered` when a declared action never fires (catching dead `enabledWhen` guards).
- `SuspendModelChecker.Builder.failOnPendingActions()` to fail complete runs that end with unfinished driver action jobs (such as an action stranded on an unresolved deferred), ignoring long-lived `envScope` jobs.

### Fixed
- `evaluateContractVerdict` and `TlcRunner.verifyContract` now require explicit `expectedWitnessInvariant` and either `expectedFaultProperty` or `expectFaultLiveness = true` so unrelated invariant failures cannot falsely pass a contract verdict.
- `StepDispatcher` now reports virtual-timer deadline overflow (`nowMs + delayMs > Long.MAX_VALUE`) as a `PropertyViolation("virtual clock")` instead of silently dropping the timer.
- `CoreModelChecker` liveness counterexample construction now handles nullable states where `null` disables weak fairness without crashing.
- `CoreModelChecker.replay()` now enforces `deadlockFree()` at the final state so initial-state deadlocks reproduce under replay.

## [0.3.0] - 2026-12-21

### Added
- Real Circuit `RetainedStateRegistry` hosting in `CircuitModelChecker` (`LocalRetainedStateRegistry`) plus `.recreateScreen(label, enabledWhen, onRecreate)` to explore configuration-change / screen-recreation interleavings where `rememberRetained` survives while plain `remember` resets and `LaunchedEffect` restarts.
- `CircuitModelChecker.Builder.provideLocals { env -> listOf(...) }` for supplying Compose `CompositionLocal`s (such as `LocalLifecycleOwner` or app-specific locals) into presenter runs and across `recreateScreen`.
- `CircuitModelChecker.forPresenterWithDispatcher(env = { dispatcher -> ... }, presenter)` so presenters that inject a `CoroutineDispatcher` or external `CoroutineScope` can route background `delay` / `withTimeout` work onto the checker's deterministic virtual clock.
- `recordTrace(vararg labels, observe)` on `CircuitModelChecker` and `SuspendModelChecker`, capturing settled step-by-step observations directly from Level A runs for inspection or Level C `:formal-circuit-tla` conformance checking.

## [0.2.0] - 2026-12-21

### Added
- `action(label, repeat, run)` overload on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder` for declaring repeated steps (e.g. double-taps, retries) without duplicating action blocks.
- `maxRuns(limit)` budget on `CircuitModelChecker.Builder` and `SuspendModelChecker.Builder`, returning `ExplorationResult.Truncated` if hit before all orderings finish.
- `ExplorationResult.assertPassed()` (fails on violation, truncation, or uncovered witness) and `CoreCheckResult.assertExhausted()` (fails on safety violation, liveness violation, or inconclusive budget hit).
- `DeferredCall<E, A>` (Arrow `Either`-typed suspend call gate with invocation counter), `RecordingNavigator` (non-suspending Circuit `Navigator` recording `goTos`, `pops`, `resetRoots`, and back stack), and `CoreCheckResult.toEither()` (`Either<CoreCheckResult.Incomplete, CoreCheckResult.Exhausted>`).
- Expanded `:formal-circuit-tla`: typed `TlaValue` ADT (`Str`, `Bool`, `Num`, `Seq`, `Set`, `Record`) + `tlaRecord`, `TlcResult.toEither()` / `assertPassed()`, `TraceConformanceResult.toEither()` / `assertAccepted()`, `TlcRunner.validateRecords`, and `recordCoreTrace` bridging Arrow `Raise` reducers directly to TLC trace conformance.
- Bundled public TLA+ contracts (`CircuitPresenterContract`, `SingleFlightContract`, `StaleQuoteContract`, `SessionLogoutContract`) staged automatically onto TLC's `-DTLA-Library` path, 3-part Arrow `Either` contract verdicts (`verifyContract` / `evaluateContractVerdict` checking `pristine`, `fault`, and reachability `witness`, inspired by `@0no-co/react-tla`), and typed TLC counterexample parsing (`TlcTraceState` on `TlcResult.SafetyViolated` and `LivenessViolated`).
- Bounded rewrite equivalence checker (`checkEquivalence` + `EquivalenceResult` with `toEither()` / `assertEquivalent()`) comparing two Arrow `Raise` reducers across all reachable `(RefState, CandState)` pairs.
- Bundled agent skill at `skills/formal-circuit/SKILL.md`.
- Guarded actions (`enabledWhen`) and witness coverage goals (`.cover(...)`, returning `ExplorationResult.Uncovered` if never reached) on `CircuitModelChecker` and `SuspendModelChecker`.
- `CoreModelChecker.forEither(...)` and `.onRejected(...)` for direct Arrow `Either` reducer checking.
- Deterministic virtual time (`.advanceTime(label, duration)` on `CircuitModelChecker` and `SuspendModelChecker`), firing `delay` and `withTimeout` timers in chronological order while cancelling timers on scope/screen cancellation.
- Level A→B stuttering refinement checking (`.refines(coreSpec) { ... }` on `CircuitModelChecker` and `SuspendModelChecker`), verifying initial abstract state and every emitted/settled step against a pure `CoreModelChecker` spec.

### Changed
- **Breaking (0.x):** `ExplorationResult<S>` is now a sealed interface (`Passed` | `Violated` | `Truncated` | `Uncovered`) with Arrow `toEither()` and `assertPassed()`; collapsed `leaveScreen` to a single default-parameter signature (`leaveScreen(label = "LeaveScreen", onLeave = {})`).

## [0.1.0] - 2026-12-21

### Added
- `CircuitModelChecker`: bounded breadth-first ordering exploration for real Slack Circuit presenters under Molecule on a single-threaded stepped dispatcher, with emission-time invariant checks, `leaveScreen()`, `eventually`, optional structural state fingerprinting, and shortest replayable counterexamples.
- `SuspendModelChecker`: bounded ordering exploration for plain `suspend` code (use cases, repositories, SDK wrappers) with isolated driver and environment scopes and optional state fingerprinting.
- `CoreModelChecker`: exhaustive finite-state BFS over pure Arrow `Raise`/`Either` reducers (`Raise<Rejection>.(State, Input) -> Transition<State, Effect>`), with per-state (`always`), per-edge (`onStep` before deduplication, distinguishing rejections from no-ops and inspecting emitted effects), explicit state/transition/time budgets returning `CoreCheckResult.Inconclusive`, and weak-fairness temporal liveness (`fair` + `leadsTo` returning `CoreCheckResult.LivenessViolated`).
- Experimental submodule `:formal-circuit-tla`: pinned TLC (`tla2tools.jar` `v1.8.0`, SHA-256 verified) runner and finite-prefix trace conformance with explicit reachability witnesses (`TraceNotComplete`).
- Quality & release infrastructure: multi-module Gradle layout (`:formal-circuit`, `:formal-circuit-tla`) with `gradle/libs.versions.toml`, Kotlin explicit API mode, Kotlin ABI validation (`formal-circuit/api/formal-circuit.api`), detekt + ktlint, Sonatype Central snapshot and 1-click release workflows, Renovate JDK tracking (`.github/.java-version`), `CONTRIBUTING.md`, `SECURITY.md`, and `docs/{guide,decisions,publishing}.md`.

[Unreleased]: https://github.com/wiyarmir/formal-circuit/compare/v0.6.0...HEAD
[0.6.0]: https://github.com/wiyarmir/formal-circuit/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/wiyarmir/formal-circuit/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/wiyarmir/formal-circuit/releases/tag/v0.4.0
[0.3.0]: https://github.com/wiyarmir/formal-circuit/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/wiyarmir/formal-circuit/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/wiyarmir/formal-circuit/releases/tag/v0.1.0
