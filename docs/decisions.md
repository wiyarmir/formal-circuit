# Architecture & Product Decisions

These decisions govern `wiyarmir/formal-circuit` through 1.0.

## 1. Scope of 1.0

- **In scope (`es.wiyarmir.circuit:formal-circuit`):**
  - Bounded ordering exploration of real Slack Circuit presenters (`CircuitModelChecker`) and plain suspend code (`SuspendModelChecker`) on a stepped single-thread dispatcher.
  - Finite-state explicit-state model checking of pure Arrow `Raise`/`Either` transition cores (exhaustive over the declared finite model), with per-state and per-edge checks (including rejections and emitted effects).
  - State fingerprinting (exact structural keys in the pure core; optional caller-supplied fingerprint in bounded exploration to prune duplicate states).
  - Invariants and temporal properties (`eventually` in bounded runs; fair `leadsTo` in finite-state checks as a dedicated milestone after safety).
  - Shortest replayable counterexamples (action sequence for safety; prefix + repeating cycle for liveness).
- **Separate experimental module (`formal-circuit-tla`):**
  - TLA+ specification checking via pinned TLC (`tla2tools.jar`, Gradle `JavaExec`) and finite-prefix trace conformance with explicit reachability witnesses and negative-control impossible-trace tests.
  - Ships as an experimental add-on for cross-class protocols; not part of the 1.0 API stability promise.
- **Not adopted (and why):**
  - **Arrow Optics (`arrow-optics`):** skipped. Does nothing for verification (lenses compile to the same `.copy(` transitions), and real presenter code rarely nests immutable updates deeply enough to justify KSP overhead.
  - **Arrow STM (`arrow-fx-stm`):** skipped. STM cannot guard network, disk, or SDK I/O; single-state in-memory updates are already atomic via `MutableStateFlow.update`, and serialized I/O is better handled by a confined coroutine / `Channel` actor.

## 2. Honest claims

Every document, KDoc, and report states exactly what a pass means and what it does not cover:
- Bounded exploration (`CircuitModelChecker`, `SuspendModelChecker`) checks only the declared finite actions in FIFO coroutine order; a pass proves nothing beyond those bounds.
- Pure-core finite-state checking is exhaustive only over the declared finite domain and effect model; the Compose shell and effect interpreter remain outside the reducer.
- Exhausting a state or time budget returns **inconclusive**, never a silent pass.
- No documentation claims "proves correct" or "bug-free".

## 3. Quality bar

- Kotlin **explicit API mode** (`explicitApi()`) enabled from M1.
- **Binary compatibility validation** (Kotlin Gradle Plugin `abiValidation`) checked in CI; `.api` dump frozen before 1.0.
- KDoc on every public type, method, and property.
- Static analysis: `detekt` (with `detekt-rules-ktlint-wrapper`) clean in CI.
- Determinism: the library's own test suite must be flake-free (verified with a 50× repeat run in CI before M3/RC).
- **Broken-variant convention:** every property in samples and tests is paired with a negative control showing it failing on a broken variant.
- Documentation: a 10-minute getting-started guide, how to model inputs and abstractions, how to read and replay a counterexample, and explicit limits.

## 4. Compatibility & toolchain

JVM/Android only for 1.0 (no multiplatform). Primary target matches the consuming Android toolchain; CI tests this baseline (and latest Maven Central stable when newer):

| Component | Version |
|---|---|
| JDK / JVM target | 21 |
| Gradle | 9.9.4 |
| Kotlin & Compose compiler plugin | 2.5.0 (`-Xcontext-parameters`) |
| Arrow (`arrow-core`) | 2.4.0 |
| Slack Circuit (`circuit-runtime-presenter`) | 0.40.0 |
| Cash App Molecule (`molecule-runtime`) | 2.3.0 |
| JetBrains Compose Runtime (JVM) | 1.13.0 |
| `kotlinx-coroutines-core` | 1.11.0 |
| JUnit Jupiter (test runner) | 6.1.3 |

## 5. Module layout & public API outline

- Root module (`es.wiyarmir.circuit:formal-circuit`):
  - `CircuitModelChecker` / `Action` — bounded exploration of real `Presenter<S>` under Molecule.
  - `SuspendModelChecker` — bounded exploration of plain `suspend` code.
  - `CoreModelChecker` (M2) — exhaustive finite-state BFS over pure `Raise<Rejection>.(State, Input) -> Transition<State, Effect>` reducers.
  - Shared result types: `ExplorationResult`, `Failure`, `PropertyViolation`.
- Experimental submodule (`es.wiyarmir.circuit:formal-circuit-tla`, M3):
  - TLC runner and trace-conformance harness.

## 6. Performance budgets

- Default bounds finish in seconds on a laptop.
- CI runs a regression benchmark against the stated budget.
- Exceeding a state, round, or task budget fails clearly (or returns `Inconclusive`) rather than hanging.

## 7. Versioning, privacy & release

- Semantic versioning: `0.x` until validated against three real presenters and the real logout flow.
- `CHANGELOG.md` maintained from `0.1.0`.
- Release workflow (Maven Central signing, `es.wiyarmir.circuit:formal-circuit`) is prepared and dry-run tested only; no public publish, GitHub release, or visibility change happens without explicit owner approval.
- Zero proprietary code or identifiers in this repository; all samples are invented.
