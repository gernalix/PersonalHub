# PersonalHub

PersonalHub is a local-first Android app for managing everyday information in one place. It brings together timers, places, contacts, expenses, shipments, reminders and personal history. You can enter and edit records manually without an AI service or subscription.

- [User guide](docs/HUB_USER_GUIDE.md)
- [Privacy policy](docs/PRIVACY_POLICY.md)
- [Architecture](docs/ARCHITECTURE.md) and [database relationships](docs/DATABASE_RELATIONS.md)
- [Developer guide](docs/START_HERE.md)
- [Security and reporting](SECURITY.md)

## Isolated QA build

[Android instrumentation](.github/workflows/android-instrumentation-ci.yml) builds the isolated `.qa` app with a development certificate on GitHub Actions. Its Ubuntu runner uses JDK 21, the checked-in wrapper and the [pinned SDK setup](tools/ci_android_sdk.sh). Only use synthetic data on this ephemeral emulator. Keep signing keys, family or financial information and backups out of the checkout.

Most features work offline. Optional integrations require their own configuration and consent. The repository contains no active banking destination. A maintainer can pin a hostname outside the checkout in `~/.config/personalhub/banking-host` for local builds. CI always uses a reserved `.invalid` hostname and rejects live banking requests. A hostname compiled into an Android app is visible to anyone who has that app. Never store credentials in this file.

## Checks

All code verification runs on [GitHub Actions](https://github.com/gernalix/PersonalHub/actions). Every push to `task/**` or `main` runs the standard checks and validates the optional test selections. Pull requests retain their path filters. Each workflow also supports **Actions → Run workflow** on a selected branch. Jobs use standard GitHub-hosted Ubuntu runners, read-only repository access and synthetic inputs. They do not upload packages, logs or diagnostic screenshots as artifacts.

| Workflow | What it checks |
| --- | --- |
| [Public source](.github/workflows/source-safety.yml) | Gradle wrapper integrity, workflow syntax, sensitive file types, private identifiers and credentials in Git history |
| [Backup compatibility](.github/workflows/backup-compatibility.yml) | Test interoperability with age in both directions, verify synthetic databases of 50, 150 and 500 MB and restore the largest |
| [Architecture](.github/workflows/architecture-boundaries.yml) | Module boundaries, database relationships and timestamp types |
| [Tooling and migrations](.github/workflows/android-consumer-preflight.yml) | NV increments on integration, host tools, simulated device commands, archive recovery and upgrades of synthetic databases |
| [PH Explorer](.github/workflows/explorer.yml) | Synthetic snapshots, database search, charts and offline Leaflet/D3 interactions in headless Chrome |
| [Public dependency graph](.github/workflows/dependency-graph.yml) | Gradle classpaths and proposed public constraints, each bound to its commit and input digest |
| [Perfetto](.github/workflows/perfetto.yml) | Trace processor and Python packages using a synthetic trace |
| [Android tests and lint](.github/workflows/android-unit-ci.yml) | JVM and Robolectric tests across the app and libraries, a summary of passes, failures and skips, the full Gradle check and Android lint |
| [Android instrumentation](.github/workflows/android-instrumentation-ci.yml) | Search, history, persistence and [widget upgrades](#widget-upgrades) from the previous and oldest public releases on Android 15 |
| [Optional tests](docs/OPTIONAL_TESTS.md) | Choose all groups or a single group, including Android recovery, location, persistence, offline links, minified builds and shortcut benchmarks |
| [Unsigned Play checks](.github/workflows/play-store-preflight.yml) | Listing assets, Play lint, merged manifest, unsigned bundle and native-library alignment |

The workflow tags resolve to the exact commit SHAs in [actions.lock](.github/workflows/actions.lock). To update a dependency, review its release, run `gh actions-lock`, inspect the resolved commits and require the hosted source and workflow checks. The repository also restricts allowed actions to reviewed SHAs. The Python wheel lists under `.github/ci/` target CPython 3.12 on Ubuntu x86-64. Review the versions and SHA-256 hashes before updating them.

Before starting Gradle on a runner, the SDK setup script checks both launcher scripts, the wrapper JAR and the distribution settings. On upgrades, review the script changes, compare the JAR and distribution with [Gradle's published checksums](https://gradle.org/release-checksums/) and update `.github/ci/gradle-wrapper.sha256`. The backup test also verifies the [age release](https://github.com/FiloSottile/age/releases/tag/v1.3.2) before use. It fails if the reference interoperability test is skipped.

Before integrating, read the results from a clean checkout with Git and GitHub CLI using `python3 -B tools/github_checks.py`. The reader checks the repository, workflow path, commit, run URL and latest job results. Missing, skipped, pending and failed jobs block integration. Use the same rule after integration. Never rerun checks on the workstation or another provider.

For targeted Kotlin API reviews, the tooling workflow accepts optional public `symbol` and `forbid` literals. The hosted tooling suite checks the project capsule against a synthetic registry and exercises the PH delivery command with a mock transport. Private provider software and real delivery stay outside CI.

Device-specific behavior still needs separate verification on the intended hardware. Distribution signing, personal backups and delivery remain private.

## Widget upgrades

Every push to `main` or `task/**` runs two required jobs on separate Android 15 emulators.
The [build script](tools/build_ci_widget_upgrade.sh) follows first-parent changes to `NV.txt`.
It checks the package IDs and version codes and fails on missing history or a gap at the latest release.

| Job | Installations on the same emulator |
| --- | --- |
| `widget-upgrade` | Previous release → candidate |
| `widget-retained` | Oldest public release → previous release → candidate |

With just two releases in Git, the second path uses the published current release as its intermediate step.
The job summary identifies every source commit. A release supplies its own widget setup test. Older snapshots
that predate the test receive only its first released instrumentation source, leaving the app code unchanged.

[The device test](app/src/androidTest/java/com/gernalix/personalhub/WidgetUpgradeDeviceTest.kt) binds two
Substances actions, a Timer event, a macro and a Quick session to an Android widget host. It uses the old
app's configuration screens and keeps the substance `T` widget intact. It clears the other cached labels
and click targets to exercise recovery. Each [in-place upgrade](tools/run_ci_instrumentation.sh) preserves
app data and widget IDs. No widget is added or configured again. A new provider requires a new fixture.

Before launching the new app's UI, the test checks the original bindings, labels and click targets.
It then taps the widgets. A refused intake or a missing History event must produce a failure message
and leave stock unchanged. A successful `T added` must match one 2 mg intake on screen in History,
Substances History and Manage intakes. The test rechecks saved data and all three views after restarting
the process and verifies that foreground recovery repairs blank widgets without repeating their actions.

The [unit workflow](.github/workflows/android-unit-ci.yml) also requires passing reports for the widget
regressions covering feedback, rollback and profile ownership. A skipped or missing case blocks integration.

## Source history

This repository starts with a reviewed source snapshot. It contains no previous release attachments, operational records or private Git history. Please use synthetic examples when reporting a problem.
