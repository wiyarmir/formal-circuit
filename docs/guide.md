# Getting Started with `formal-circuit` (10-Minute Guide)

`formal-circuit` gives you two levels of model checking in plain Kotlin, plus an experimental TLA+ module:

1. **Bounded ordering exploration** (`CircuitModelChecker`, `SuspendModelChecker`) — runs your **real** Circuit `Presenter` or `suspend` use case on a single-threaded stepped dispatcher and tries every ordering of a declared finite set of actions.
2. **Finite-state core checking** (`CoreModelChecker`) — exhaustively explores every reachable state and edge of a pure Arrow `Raise`/`Either` transition function, checking safety invariants and weak-fairness `leadsTo` liveness properties.

Neither level proves unrestricted correctness for all inputs. Each tells you exactly what was checked and prints the shortest counterexample when a property fails.

---

## 1. Add the dependency

```kotlin
dependencies {
  testImplementation("es.wiyarmir.circuit:formal-circuit:0.6.0")
}
```

For `main`-branch snapshots from Sonatype Central:

```kotlin
repositories {
  mavenCentral()
  maven("https://central.sonatype.com/repository/maven-snapshots/")
}

dependencies {
  testImplementation("es.wiyarmir.circuit:formal-circuit:0.7.0-SNAPSHOT")
}

// Optional while iterating on snapshots: bypass Gradle's 24h changing-module cache.
configurations.all {
  resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}
```

Requirements: JVM 21+ runtime for tests (bytecode targets JVM 21), Kotlin 2.5+, Circuit 0.40+, Molecule 2.3+, Arrow 2.4+.

---

## 2. Your first check on a real Circuit presenter

Put all mutable test doubles (fake flows, `CompletableDeferred` call gates, recorded side effects) into a fresh per-run `Env`:

```kotlin
class Env {
  val prices = MutableStateFlow<Double?>(null)
  val orderCall = CompletableDeferred<Unit>()
  val pricesShownAtTap = mutableListOf<Double>()
  val orders = mutableListOf<Double>()
}

val checker = CircuitModelChecker.forPresenter(::Env, ::MyQuotePresenter)
  .action("Price(100)") { env, _ -> env.prices.value = 100.0 }
  .action("Price(105)") { env, _ -> env.prices.value = 105.0 }
  .action("TapBuy") { env, state ->
    state.price?.let { env.pricesShownAtTap += it }
    state.eventSink(Buy)
  }
  .action("OrderReturns") { env, _ -> env.orderCall.complete(Unit) }
  .leaveScreen()
  .invariant("order at a price the user saw when tapping") { env, _ ->
    env.orders.forEach { assertTrue(it in env.pricesShownAtTap, "ordered at $it, saw ${env.pricesShownAtTap}") }
  }
  .build()

val result = checker.check().assertPassed()
```

### How to model inputs

- **Streams:** use `MutableStateFlow` or `MutableSharedFlow(replay = 1)` in `Env`; each `.action(...)` emits one value.
- **Suspend calls:** gate them with `DeferredCall<E, A>` (Arrow `Either`) or `CompletableDeferred<T>` in `Env`. One action starts the operation (e.g. tapping a button); another completes the gate with `succeed(...)` or `fail(...)`.
- **Guarded actions:** pass `enabledWhen = { env, state -> ... }` to skip actions that cannot fire yet (e.g. replying before a call starts), cutting factorial blowup.
- **Repeated inputs:** each declared action runs once per ordering. To test a double-tap, use `.action("Tap", repeat = 2) { ... }` (registers `"Tap#1"` and `"Tap#2"`).
- **Typed actions (`0.6.0-SNAPSHOT`):** use `.actionOnState<Ready>("Tap", maxFirings = 2) { _, state -> state.eventSink(Tap) }` to act only in `Ready`. An optional `enabledWhen` also receives `Ready`; `maxFirings` defaults to one and uses the same numbered labels as `repeat`.
- **Recorded callbacks (`0.6.0-SNAPSHOT`):** put a `RecordingEventSink<Event>()` in each `Env` and pass it directly as an `(Event) -> Unit` callback. Its `.events` lists calls in order, as does `RecordingNavigator.events` for mixed `GoTo`, `Pop`, and `ResetRoot` calls.
- **Witness coverage:** call `.cover("reached confirmation") { env, state -> ... }` so `check()` returns `ExplorationResult.Uncovered` (failing `assertPassed()`) if the scenario is never reached.
- **Run budget:** call `.maxRuns(limit)` to cap exploration; if hit, `check()` returns `ExplorationResult.Truncated` and `assertPassed()` throws rather than silently passing.
- **Navigation away & config changes:** call `.leaveScreen()` (or `.leaveScreen { env -> env.leftScreen = true }`) to test permanent disposal, and `.recreateScreen()` to simulate configuration changes (`rememberRetained` survives while plain `remember` resets and `LaunchedEffect` restarts). On `0.6.0-SNAPSHOT`, add `.assertNoNavigationAfterLeave { it.navigator }` to check the per-run navigator for new calls during cancellation, the leave callback, and later settled steps. Calls before leaving are allowed.
- **Custom `CompositionLocal`s & injected IO dispatchers:** call `.provideLocals { env -> listOf(LocalLifecycleOwner provides env.owner) }` to supply locals like `LocalLifecycleOwner` (for `LifecycleStartEffect`), and use `CircuitModelChecker.forPresenterWithDispatcher(::Env, ::presenter)` to pass the checker's virtual-clock `CoroutineDispatcher` into presenters that inject an IO dispatcher.
- **Plain `suspend` code (use cases, repositories, SDK wrappers):** use `SuspendModelChecker.forCode { scope -> Env(scope) }` and pass `scope` as your IO scope/dispatcher.

### How to read and replay a counterexample

When a property fails, `ExplorationResult.Violated.toString()` (and `assertPassed()`) prints the shortest action sequence found and a one-line replay call:

```text
'order at a price the user saw when tapping' violated after Price(100) → TapBuy → Price(105) → OrderReturns: ordered at 105.0, saw [100.0]
last state: State(price=105.0, submitting=false, done=true, ...)
@Test fun replay() = checker.replay("Price(100)", "TapBuy", "Price(105)", "OrderReturns")
```

Paste `checker.replay(...)` into a JUnit test to step through that exact ordering in a debugger.

### Optional state fingerprinting

If your bounded run has 6–7 actions and many prefixes converge to the same observable state, supply `.fingerprint { env, state -> ... }` (an immutable value without lambdas) to prune duplicate branches at the same depth. Fingerprinting cannot be combined with history-based `eventually` checks, and is only as sound as the state your fingerprint captures.

---

## 3. Exhaustive finite-state checking with Arrow `Raise`/`Either`

When you want to check **all** reachable states (not just one occurrence of each action) — or check temporal liveness (`leadsTo`) — extract the decision logic into a pure reducer:

```kotlin
fun Raise<BuyRejected>.reduce(s: BuyCore, input: BuyInput): Transition<BuyCore, BuyEffect> = when (input) {
  BuyInput.Tap -> {
    ensure(!s.inFlight) { BuyRejected.AlreadySubmitting }
    ensure(!s.navigated) { BuyRejected.AlreadyNavigated }
    val rate = ensureNotNull(s.rate) { BuyRejected.RatesUnavailable }
    Transition(s.copy(inFlight = true), listOf(BuyEffect.Compute(rate)))
  }
  // ...
}

val result = CoreModelChecker.forReducer(BuyCore(), ::enabledInputs) { s, i -> reduce(s, i) }
  .always("never in-flight without rates") { s -> assertTrue(!(s.inFlight && s.rate == null)) }
  .onStep("second tap while in-flight is rejected") { step ->
    if (step.from.inFlight && step.input == BuyInput.Tap) {
      assertEquals(Either.Left(BuyRejected.AlreadySubmitting), step.outcome)
    }
  }
  .fair("compute resolves", enabled = { it.inFlight }, taken = { _, i, _ -> i is BuyInput.ComputeDone })
  .leadsTo("in-flight resolves", trigger = { it.inFlight }, goal = { !it.inFlight })
  .build()
  .check()

assertIs<CoreCheckResult.Exhausted<*, *, *, *>>(result)
```

- `always` checks every reachable state.
- `onStep` checks every transition **before** state deduplication, distinguishing `Either.Left` rejections from `Either.Right` no-ops and inspecting emitted `Transition.effects`.
- `deadlockFree(allowTerminal)` fails with `CoreCheckResult.Violated` (`property = "deadlock-free"`) if any reachable non-terminal state has zero accepted transitions (empty `inputs` or all inputs rejected), and is also enforced on the final state by `replay()`.
- `leadsTo` checks temporal progress under declared weak-fairness assumptions (`fair`), returning `CoreCheckResult.LivenessViolated(prefix, cycle, cycleStartState)` on deadlock (empty `cycle`) or fair starvation lasso (non-empty `cycle`).
- If `maxStates`, `maxTransitions`, or `timeout` is hit, `check()` returns `CoreCheckResult.Inconclusive` — never a silent pass.

---

## 4. Test convention: prove every property can fail

A property you have never seen fail can pass vacuously. Pair invariants with `.cover("...")` reachability witnesses and `.requireAllActionsFired()` (or inspect `Passed.actionCounts`) to catch dead `enabledWhen` guards, plus a negative-control test (a broken variant with a guard removed or reordered) asserting the checker catches it on the expected property name. Use `.failOnPendingTimers()` and `SuspendModelChecker.Builder.failOnPendingActions()` to catch leaked timers or stranded driver jobs.

---

## 5. Limits (read before trusting a pass)

- **Bounded exploration (`CircuitModelChecker`, `SuspendModelChecker`):**
  - Explores only the declared finite actions (each once, or `repeat = k` times) in FIFO coroutine order on the checker's dispatcher.
  - Work that escapes to `Dispatchers.IO`, real threads, or wall-clock time is not controlled unless injected via `forPresenterWithDispatcher`.
  - Virtual time advances only on declared `.advanceTime(...)` steps (whole-millisecond precision; incompatible with `fingerprint` pruning).
  - After each action the checker runs queued work until idle, capped at 100 rounds of at most 10,000 tasks (failing as `'settles'` if exceeded). Multiple snapshot writes between two rounds coalesce into one emitted state, as within one frame.
  - Presenter work runs only between actions; an action that waits on the presenter times out and fails with its own label.
  - `CircuitModelChecker` hosts a real Circuit `RetainedStateRegistry` (for `recreateScreen`) and accepts custom `CompositionLocal`s via `provideLocals`; `RecordingNavigator` and `DeferredCall` cover navigation and async call gates.
  - Each BFS breadth level is held in memory and action count scales factorially (`~e·n!` without `enabledWhen` or fingerprinting); keep `n <= 7`.
- **Finite-state core (`CoreModelChecker`):**
  - Exhaustive only over the declared finite state/input domain and effect model.
  - The Compose shell, effect interpreter, and real coroutine scheduling remain outside the reducer.
  - Non-terminal states with outgoing edges are assumed not to stutter forever during `leadsTo` checks; only terminal states with no outgoing edges are reported as deadlocks.
- **Experimental TLA+ module (`:formal-circuit-tla`):**
  - Trace conformance checks finite-prefix compatibility (a witness reaching the final observation); it does not prove implementation liveness or cover unrecorded behaviors.
