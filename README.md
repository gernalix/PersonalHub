# PersonalHub

PersonalHub is a local-first Android app for managing everyday information in one place. It brings together timers, places, contacts, expenses, shipments, reminders and personal history. You can enter and edit records manually without an AI service or subscription.

- [User guide](docs/HUB_USER_GUIDE.md)
- [Privacy policy](docs/PRIVACY_POLICY.md)
- [Architecture](docs/ARCHITECTURE.md) and [database relationships](docs/DATABASE_RELATIONS.md)
- [Developer guide](docs/START_HERE.md)
- [Security and reporting](SECURITY.md)

## Build an isolated QA app

Use a JDK 21 toolchain, the checked-in Gradle wrapper and Android SDK platform 37.1. Set `ANDROID_HOME` or use an untracked `local.properties`. See [the SDK preparation script](tools/ci_android_sdk.sh) for the packages used on GitHub.

```sh
./gradlew --no-daemon --max-workers=2 :app:assembleQa -Ppersonalhub.cloudQa=true
```

This creates `app/build/outputs/apk/qa/app-qa.apk` with the isolated `.qa` application ID and a development certificate. Use an empty test profile with synthetic data. Keep signing keys, family or financial information and backups out of the checkout. The QA package is for testing only.

Most features work offline. Optional integrations require their own configuration and consent. The repository contains no active banking destination. A maintainer can pin a hostname outside the checkout in `~/.config/personalhub/banking-host` for local builds. CI always uses a reserved `.invalid` hostname and rejects live banking requests. A hostname compiled into an Android app is visible to anyone who has that app. Never store credentials in this file.

## Checks

Each [GitHub Actions workflow](https://github.com/gernalix/PersonalHub/actions) can run manually from **Actions → Run workflow**. Changes to `main` and pull requests trigger the relevant checks. Jobs use standard Ubuntu runners, read-only repository access and synthetic inputs. They do not upload packages, logs or diagnostic screenshots as artifacts.

| Workflow | What it checks |
| --- | --- |
| [Public source](.github/workflows/source-safety.yml) | Gradle wrapper integrity, workflow syntax, sensitive file types, private identifiers and credentials in Git history |
| [Backup compatibility](.github/workflows/backup-compatibility.yml) | Test interoperability with age in both directions, verify synthetic databases of 50, 150 and 500 MB and restore the largest |
| [Architecture](.github/workflows/architecture-boundaries.yml) | Module boundaries, database relationships and timestamp types |
| [Tooling and migrations](.github/workflows/android-consumer-preflight.yml) | Host tools, simulated device commands, archive recovery and upgrades of synthetic databases |
| [PH Explorer](.github/workflows/explorer.yml) | Synthetic snapshots, database search, charts and offline Leaflet/D3 interactions in headless Chrome |
| [Android tests and lint](.github/workflows/android-unit-ci.yml) | JVM and Robolectric tests across the app and libraries, a summary of passes, failures and skips, and Android lint |
| [Android instrumentation](.github/workflows/android-instrumentation-ci.yml) | QA packages on a disposable Android 15 emulator, including search, history, widgets and persistence |
| [Unsigned Play checks](.github/workflows/play-store-preflight.yml) | Listing assets, Play lint, merged manifest, unsigned bundle and native-library alignment |

The workflow tags resolve to the exact commit SHAs in [actions.lock](.github/workflows/actions.lock). To update a dependency, review its release, run `gh actions-lock`, inspect the resolved commits and verify with `gh actions-lock --verify`. The repository also restricts allowed actions to reviewed SHAs. The Python wheel lists under `.github/ci/` target CPython 3.12 on Ubuntu x86-64. Review the versions and SHA-256 hashes before updating them.

Before starting Gradle on a runner, the SDK setup script checks both launcher scripts, the wrapper JAR and the distribution settings. On upgrades, review the script changes, compare the JAR and distribution with [Gradle's published checksums](https://gradle.org/release-checksums/) and update `.github/ci/gradle-wrapper.sha256`. The backup test also verifies the [age release](https://github.com/FiloSottile/age/releases/tag/v1.3.2) before use. It fails if the reference interoperability test is skipped.

Run the fast checks from the repository root with Python 3 and Git.

```sh
python3 tools/check_public_source.py
python3 tools/check_architecture_boundaries.py
python3 tools/check_database_relations.py
python3 tools/check_play_listing.py
```

Device-specific behavior still needs separate verification on the intended hardware. Distribution signing, personal backups and delivery remain private.

## Source history

This repository starts with a reviewed source snapshot. It contains no previous release attachments, operational records or private Git history. Please use synthetic examples when reporting a problem.
