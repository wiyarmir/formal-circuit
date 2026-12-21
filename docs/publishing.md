# Publishing (`es.wiyarmir.circuit:formal-circuit`)

Publishing uses [vanniktech/gradle-maven-publish-plugin](https://github.com/vanniktech/gradle-maven-publish-plugin) targeting Sonatype Central Portal (`publishToMavenCentral(automaticRelease = true)`).

## One-time GitHub repository setup

Once `es.wiyarmir.circuit` is verified in Sonatype Central Portal, upload your GPG public key to a
Central-supported keyserver (`gpg --keyserver keyserver.ubuntu.com --send-keys <key-id>` or
`keys.openpgp.org`), then add these repository **Secrets** (`Settings → Secrets and variables → Actions`):

| Secret | Value |
|---|---|
| `MAVEN_CENTRAL_USERNAME` | Sonatype Central user token username |
| `MAVEN_CENTRAL_PASSWORD` | Sonatype Central user token password |
| `SIGNING_KEY` | ASCII-armored GPG private key (`gpg --armor --export-secret-keys <key-id>`) |
| `SIGNING_KEY_PASSWORD` | GPG key passphrase (leave empty if none) |

To turn on automatic `-SNAPSHOT` publishing on every push to `main`, add one repository **Variable**:

| Variable | Value |
|---|---|
| `ENABLE_SNAPSHOT_PUBLISH` | `true` |

## Snapshots

- Triggered automatically on push to `main` once `ENABLE_SNAPSHOT_PUBLISH=true`, or manually via **Actions → Publish Snapshot → Run workflow**.
- Publishes `es.wiyarmir.circuit:formal-circuit:<VERSION_NAME>` (must end in `-SNAPSHOT` in `gradle.properties`).
- Consumers add `maven("https://central.sonatype.com/repository/maven-snapshots/")`.

## 1-click Releases

1. Go to **Actions → Release → Run workflow**.
2. Enter `version` (for example `0.1.0`; optional `dry_run: true` verifies the build and `publishToMavenLocal` without uploading or tagging).
3. The workflow validates semver + tag uniqueness, runs `./gradlew check`, uploads and auto-releases to Maven Central, pushes tag `v<version>`, and creates the GitHub Release.
