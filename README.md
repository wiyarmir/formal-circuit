# formal-circuit

[![CI](https://github.com/wiyarmir/formal-circuit/actions/workflows/ci.yml/badge.svg)](https://github.com/wiyarmir/formal-circuit/actions/workflows/ci.yml)

> **Experimental.** API and behaviour will change. Not published to any repository.

Bounded model checking of real [Circuit](https://github.com/slackhq/circuit) presenters, plus an experimental
TLA+ track (in progress). It runs your real `Presenter` under [Molecule](https://github.com/cashapp/molecule)
on a dispatcher it steps one task at a time, tries every ordering of the actions you declare, and checks your
properties on every state. When one breaks it prints the shortest ordering it found as a one-line replay
test. A pass means no ordering of the declared actions broke a property; it proves nothing beyond that bound.

The idea comes from [react-tla](https://github.com/kitten/react-tla), which checks React code against a TLA+
model of React.

## Example

```kotlin
// From src/test/.../QuoteConfirmTest.kt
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

- `Env` is built fresh for every run, so put fake flows, pending calls (`CompletableDeferred`) and recorded
  side effects (orders, navigation) there.
- Invariants run on each state as it is emitted (with `Env` as it is at that moment) and again after every
  action, so they can check side effects too.
- `leaveScreen()` adds an action that disposes the presenter, like navigating away; later actions still run.
- `eventually` runs once, after a full ordering, with the whole state history.
- The search is breadth-first over prefixes, so the first failure has the fewest actions. It costs about
  e·n! runs for n actions: 5 actions is 326 runs, about 0.2 s on a laptop.

See [`src/test`](src/test/kotlin/com/wiyarmir/formalcircuit) for two samples: a quote-then-confirm screen with
a price race, and a sign-out that races a callback SDK's refresh.

## Limits

- Actions are explored in every order but each runs once. Repeat an input by declaring it twice.
- After each action the checker runs queued work until a round finds nothing to run, up to 100 rounds of at
  most 10,000 tasks; a run still busy after that fails as `'settles' violated`. Several writes between two of
  those rounds reach the presenter as one state, as they would within one frame.
- The search keeps each breadth level in memory (n! prefixes at the last level), so keep n to about 7.
- Only coroutines on the checker's dispatcher are controlled. Work on `Dispatchers.IO`, real threads or real time
  escapes the checker. Time never advances on the checker's
  dispatcher: `delay`, `withTimeout` and `debounce` inside the presenter never fire.
- Presenter work only runs between actions. An action that waits on the presenter (awaits something only the
  presenter completes) times out and fails as `action '…' completes without waiting on the presenter`.
- No state deduplication yet: every ordering is re-run from scratch.
- `rememberRetained`, `Navigator` and other Circuit runtime pieces need fakes in `Env`.

## Building

JDK 21: `./gradlew check`. To try it from another build, `./gradlew publishToMavenLocal`.

## License

[Apache 2.0](LICENSE)
