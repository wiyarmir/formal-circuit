# Security Policy

## Reporting a vulnerability

Please do **not** open a public GitHub issue for security vulnerabilities.

Instead, report vulnerabilities privately via GitHub's [Private Vulnerability Reporting](https://github.com/wiyarmir/formal-circuit/security/advisories/new) on this repository. Include:

- A description of the issue and affected module(s) (`:formal-circuit` or `:formal-circuit-tla`).
- Minimal reproduction steps or a failing test case.
- Any known impact (e.g., arbitrary command execution in `TlcRunner`, supply-chain/artifact integrity, or silent false-pass soundness bugs in a checker).

## Supported versions

`formal-circuit` is currently in `0.x` development. Security fixes are applied to `main` and published in the next snapshot/release.

## Security notes for users

- `:formal-circuit` is a **test-only** library intended for `testImplementation`. Do not include it in production runtime classpaths.
- `:formal-circuit-tla`'s Gradle build downloads a pinned `tla2tools.jar` release verified against a hardcoded SHA-256 checksum; direct `TlcRunner` callers that pass their own JAR path are responsible for verifying its integrity. `TlcRunner` invokes `java` as a subprocess with user-supplied TLA+ spec directories—only run it on trusted specifications.
