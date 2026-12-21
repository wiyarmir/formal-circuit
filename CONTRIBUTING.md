# Contributing to `formal-circuit`

Thanks for your interest in contributing.

## Repository layout

- `formal-circuit/` — core library published as `es.wiyarmir.circuit:formal-circuit` (`CircuitModelChecker`, `SuspendModelChecker`, `CoreModelChecker`).
- `formal-circuit-tla/` — experimental TLA+ module (pinned TLC runner and trace conformance; not published).
- `gradle/libs.versions.toml` — centralized dependency and plugin versions.
- `docs/` — [getting started guide](docs/guide.md), [architecture decisions](docs/decisions.md), and [publishing](docs/publishing.md).

## Requirements

- JDK 21+ (CI runs on the version pinned in `.github/.java-version`; published bytecode targets JVM 21).
- Use the checked-in Gradle wrapper (`./gradlew`).

## Building and verifying

```bash
./gradlew check
```

`check` runs:
- Unit and model-checking tests across `:formal-circuit` and `:formal-circuit-tla` (including TLC verification).
- `detekt` with ktlint rules (`detekt.yml`).
- Kotlin binary ABI validation (`:formal-circuit:checkKotlinAbi` against `formal-circuit/api/formal-circuit.api`).

If your change intentionally updates the public API of `:formal-circuit`, regenerate the ABI dump and include the diff in your pull request:

```bash
./gradlew :formal-circuit:updateKotlinAbi
```

## Coding conventions

- **Explicit API mode** is enabled on all modules: every public declaration requires an explicit visibility modifier, return type, and KDoc.
- **Prove every property can fail:** any new checker feature or example property must include a negative-control test (a broken variant that triggers the expected counterexample).
- **Honest claims:** describe exact bounds and assumptions in KDoc and docs; do not claim unrestricted correctness.
- Keep pull requests small, focused, and passing `./gradlew check`.

## License

By contributing, you agree that your contributions will be licensed under the [Apache 2.0 License](LICENSE).
