# Changelog

All notable changes to `es.wiyarmir.circuit:formal-circuit` will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- `CircuitModelChecker`: bounded breadth-first ordering exploration for real Slack Circuit presenters under Molecule on a single-threaded stepped dispatcher, with emission-time invariant checks, `leaveScreen()`, `eventually`, optional structural state fingerprinting, and shortest replayable counterexamples.
- `SuspendModelChecker`: bounded ordering exploration for plain `suspend` code (use cases, repositories, SDK wrappers) with isolated driver and environment scopes and optional state fingerprinting.
- `CoreModelChecker`: exhaustive finite-state BFS over pure Arrow `Raise`/`Either` reducers (`Raise<Rejection>.(State, Input) -> Transition<State, Effect>`), with per-state (`always`), per-edge (`onStep` before deduplication, distinguishing rejections from no-ops and inspecting emitted effects), explicit state/transition/time budgets returning `CoreCheckResult.Inconclusive`, and weak-fairness temporal liveness (`fair` + `leadsTo` returning `CoreCheckResult.LivenessViolated`).
- Experimental submodule `:formal-circuit-tla`: pinned TLC (`tla2tools.jar` `v1.8.0`, SHA-256 verified) runner and finite-prefix trace conformance with explicit reachability witnesses (`TraceNotComplete`).
- Quality & release infrastructure: Kotlin explicit API mode, Kotlin ABI validation (`formal-circuit/api/formal-circuit.api`), detekt + ktlint, Sonatype Central snapshot and 1-click release workflows, Renovate JDK tracking (`.github/.java-version`), and `docs/guide.md`, `docs/decisions.md`, `docs/publishing.md`.
