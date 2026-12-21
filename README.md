# formal-circuit

[![CI](https://github.com/wiyarmir/formal-circuit/actions/workflows/ci.yml/badge.svg)](https://github.com/wiyarmir/formal-circuit/actions/workflows/ci.yml)

> **Experimental (`0.x`).** API and behavior may change before `1.0.0`.

Bounded and finite-state model checking for [Slack Circuit](https://github.com/slackhq/circuit) presenters and Kotlin `suspend` code, with first-class [Arrow](https://arrow-kt.io/) `Raise`/`Either` support and an experimental TLA+ module (`:formal-circuit-tla`).

- **Bounded exploration (`CircuitModelChecker`, `SuspendModelChecker`):** runs your real `Presenter` (under [Molecule](https://github.com/cashapp/molecule)) or `suspend` use case on a single-threaded stepped dispatcher, tries every ordering of your declared actions breadth-first, checks invariants on each emitted state and after each action, and prints the shortest failing ordering as a one-line replay test. A pass means no ordering of the declared actions broke a property under FIFO dispatch; it proves nothing beyond that bound.
- **Exhaustive finite-state core checking (`CoreModelChecker`):** checks every reachable state and transition of a pure Arrow `Raise`/`Either` reducer over a declared finite domain, including rejected edges, emitted effects, and weak-fairness `leadsTo` liveness properties. Exceeding a state, transition, or time budget returns `Inconclusive`, never a pass.
- **Experimental TLA+ track (`:formal-circuit-tla`):** runs pinned TLC (`v1.8.0`) on protocol specs and validates finite traces with explicit reachability witnesses.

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

println(checker.check().failure)
// 'order at a price the user saw when tapping' violated after Price(100) → Tap#1 → Price(105) → OrderReturns: …
// @Test fun replay() = checker.replay("Price(100)", "Tap#1", "Price(105)", "OrderReturns")
```

## Documentation

- [10-Minute Getting Started Guide](docs/guide.md) — modeling inputs, reading counterexamples, Arrow `Raise` core checking, and limits.
- [Architecture & Product Decisions](docs/decisions.md) — scope, honest-claims policy, toolchain, and why Optics/STM were skipped.
- [Publishing](docs/publishing.md) — Sonatype Central snapshots and 1-click releases (`es.wiyarmir.circuit:formal-circuit`).
- [Changelog](CHANGELOG.md)
- [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

## Limits

- **Bounded checkers:** each declared action runs once per ordering (repeat an input by declaring it twice). Only coroutines on the checker's dispatcher are controlled (`Dispatchers.IO` and real threads escape it). Time never advances (`delay`, `withTimeout`, and `debounce` inside the presenter never fire). Keep `n <= 7` (`~e·n!` runs without fingerprinting).
- **Finite-state core:** exhaustive only over the declared finite domain and effect model; the Compose shell and effect interpreter remain outside the reducer.

## Building

Requires JDK 21+ (CI builds on JDK 25; published bytecode targets JVM 21):

```bash
./gradlew check                                 # tests, detekt, Kotlin ABI check, and :formal-circuit-tla TLC checks
./gradlew :formal-circuit:publishToMavenLocal   # installs es.wiyarmir.circuit:formal-circuit to ~/.m2
```

## License

[Apache 2.0](LICENSE)
