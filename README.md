# formal-circuit

[![CI](https://github.com/wiyarmir/formal-circuit/actions/workflows/ci.yml/badge.svg)](https://github.com/wiyarmir/formal-circuit/actions/workflows/ci.yml)

> **Experimental (`0.x`).** API and behavior may change before `1.0.0`.

Bounded and finite-state model checking for [Slack Circuit](https://github.com/slackhq/circuit) presenters and Kotlin `suspend` code, with first-class [Arrow](https://arrow-kt.io/) `Raise`/`Either` support and an experimental TLA+ module (`:formal-circuit-tla`).

- **Bounded exploration (`CircuitModelChecker`, `SuspendModelChecker`):** runs your real `Presenter` (under [Molecule](https://github.com/cashapp/molecule) with a real Circuit `RetainedStateRegistry`) or `suspend` use case on a single-threaded stepped dispatcher with a deterministic virtual clock (`advanceTime`). Explores every ordering of your declared actions breadth-first—including `enabledWhen` guards, `recreateScreen` config changes (`rememberRetained` vs `remember`), `provideLocals`, `forPresenterWithDispatcher`, `leaveScreen`, `.cover(...)` reachability witnesses, `.requireAllActionsFired()` / `actionCounts` model coverage, `.failOnPendingTimers()`, `.failOnPendingActions()`, and `.refines(coreSpec)` stuttering refinement—and prints the shortest failing ordering as a one-line replay test. A pass means no ordering of the declared actions broke a property under FIFO dispatch; it proves nothing beyond that bound.
- **Exhaustive finite-state core checking (`CoreModelChecker`, `checkEquivalence`):** checks every reachable state and transition of a pure Arrow `Raise`/`Either` reducer over a declared finite domain, including rejected edges (`onStep`/`onRejected`), emitted effects, `deadlockFree(allowTerminal)`, weak-fairness `leadsTo` liveness, and bounded rewrite equivalence. Exceeding a state, transition, or time budget returns `Inconclusive`, never a pass.
- **Experimental TLA+ track (`:formal-circuit-tla`):** runs pinned TLC (`v1.8.0`) on protocol specs with bundled contracts (`CircuitPresenterContract`, `SingleFlightContract`, `StaleQuoteContract`, `SessionLogoutContract`), 3-part `pristine` / `fault` / `witness` verdicts, typed counterexample traces, and Level A/B → Level C trace conformance (`recordTrace` + `dedupStuttering()` / `recordCoreTrace` → `validateRecords`).

## Dependency

Published to Maven Central:

```kotlin
dependencies {
  testImplementation("es.wiyarmir.circuit:formal-circuit:0.5.0")
}
```

## Quick example

```kotlin
// From formal-circuit/src/test/kotlin/es/wiyarmir/circuit/QuoteConfirmTest.kt
val checker = CircuitModelChecker.forPresenter(::Env) { env -> RacyPresenter(env) }
  .action("Price(100)") { env, _ -> env.prices.value = 100.0 }
  .action("Price(105)") { env, _ -> env.prices.value = 105.0 }
  .action("Tap#1") { env, s -> s.price?.let { env.pricesShownAtTap += it }; s.sink(Buy) }
  .action("Tap#2") { env, s -> s.price?.let { env.pricesShownAtTap += it }; s.sink(Buy) }
  .action("OrderReturns") { env, _ -> env.orderCall.complete(Unit) }
  .invariant("at most one order") { env, _ -> assertTrue(env.orders.size <= 1) }
  .invariant("order at a price the user saw when tapping") { env, _ ->
    env.orders.forEach { assertTrue(it in env.pricesShownAtTap) }
  }
  .build()

println(checker.check())
// 'order at a price the user saw when tapping' violated after Price(100) → Tap#1 → Price(105) → OrderReturns: …
// @Test fun replay() = checker.replay("Price(100)", "Tap#1", "Price(105)", "OrderReturns")
```

The `0.6.0-SNAPSHOT` adds `.actionOnState<Ready>("Tap") { _, state -> ... }` for typed actions, ordered event logs with `RecordingNavigator.events` and `RecordingEventSink`, and `.leaveScreen().assertNoNavigationAfterLeave { it.navigator }` for post-leave navigation checks.

## Documentation

- [10-Minute Getting Started Guide](docs/guide.md) — modeling inputs, virtual time, screen recreation, Arrow `Raise` core checking, and limits.
- [Architecture & Product Decisions](docs/decisions.md) — scope, honest-claims policy, toolchain, and why Optics/STM were skipped.
- [Publishing](docs/publishing.md) — Sonatype Central snapshots and 1-click releases (`es.wiyarmir.circuit:formal-circuit`).
- [Agent Skill](skills/formal-circuit/SKILL.md) — concise playbook for writing and reviewing `formal-circuit` specs.
- [Changelog](CHANGELOG.md)
- [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

## Limits

- **Bounded checkers:** each declared action runs once per ordering (use `repeat = k` to repeat an input). Only coroutines on the checker's dispatcher are controlled (`Dispatchers.IO` and real threads escape it unless injected via `forPresenterWithDispatcher`). Virtual time advances only when `.advanceTime(...)` actions run (whole-millisecond precision; incompatible with `fingerprint`). Keep `n <= 7` (`~e·n!` runs without `enabledWhen` or fingerprinting).
- **Finite-state core:** exhaustive only over the declared finite domain and effect model; the Compose shell and effect interpreter remain outside the reducer.

## Building

Requires JDK 21+ (CI builds on JDK 25; published bytecode targets JVM 21):

```bash
./gradlew check                                 # tests, detekt, Kotlin ABI check, and :formal-circuit-tla TLC checks
./gradlew :formal-circuit:publishToMavenLocal   # installs es.wiyarmir.circuit:formal-circuit to ~/.m2
```

## License

[Apache 2.0](LICENSE)
