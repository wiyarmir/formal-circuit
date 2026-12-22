# AGENTS.md

Read `CONTRIBUTING.md` for layout, requirements, and coding conventions, and `skills/formal-circuit/SKILL.md` for how to write and review checks using the library.

## Repo-specific rules

- **Verify before pushing:** run `./gradlew check` (runs unit/model tests, TLC conformance, detekt/ktlint, and Kotlin binary ABI validation).
- **ABI dumps:** whenever public API in `:formal-circuit` changes, run `./gradlew :formal-circuit:updateKotlinAbi` as a **separate** invocation before `./gradlew check` (combining both in one Gradle invocation triggers an implicit-dependency error).
- **Explicit API mode:** every public declaration needs explicit visibility, return type, and KDoc.
- **Pure-JVM Compose only:** depend on `org.jetbrains.compose.runtime:*`, never `androidx.compose.*` (which throws `NotImplementedError` off Android).
- **Soundness & negative controls:** pair every new checker capability or property with a broken-variant / negative-control test showing it can fail; never claim unrestricted correctness beyond checked bounds.
- **Versioning & releases:** keep `VERSION_NAME` at `*-SNAPSHOT` on `main`. Releases run via `.github/workflows/release.yml` (`workflow_dispatch`, `-PVERSION_NAME=<ver>`), which publishes to Maven Central, creates the GitHub Release/tag, and opens the next `-SNAPSHOT` bump PR automatically.
