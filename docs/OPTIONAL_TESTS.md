# Optional tests on GitHub Actions

Use [Optional tests](https://github.com/gernalix/PersonalHub/actions/workflows/optional-tests.yml) on the public PersonalHub repository. Select **Run workflow**, choose the revision and leave **suite** set to **all**, or pick one group. The workflow never publishes an APK, a trace or a test archive.

A normal push to `task/**` or `main` runs the selector and safety tests. To include the entire matrix in both the candidate and integration checks, include `[ph-optional-all]` in the head commit message. [The result reader](../tools/github_checks.py) verifies the exact list of jobs for that revision. Running one group is useful for diagnosis and cannot replace a full matrix. Groups run independently with a concurrency limit and no fail-fast cancellation.

On the hosted PersonalHub runners, Gradle resolves plugins and dependencies for both standard and optional workflows. It tries [Google's public mirror of Maven Central](https://docs.cloud.google.com/docs/buildpacks/java) before the direct Central endpoint. An optional package build can switch to the direct endpoint after a dependency lookup error. Compilation and test errors fail the group. The version catalog and dependency constraints apply on either path.

## Coverage

| Groups | What they exercise |
| --- | --- |
| `database`, `history`, `records` | Large history queries and keyset pagination, interoperability with age, the Linux export comparison, encrypted recovery of a synthetic archive, history sessions, editors, links and undo |
| `core`, `storage`, `retention`, `attachments`, `exports` | Protected backups, file publication, Android’s Storage Access Framework, photo bytes, concurrent writes, 50/150/500 MB workloads and delayed automatic exports |
| `startup`, `staging`, `retired`, `runtime` | Startup recovery, cache cleanup, disabled legacy data, countdown, notification history, packaged OCR and automatic export timing |
| `restore`, `foreground`, `restore-google`, `bundle-commit`, `bundle-pending` | Confirmation and recovery in foreground and background, with and without Google services. Deliberate process interruption requires the expected phase marker and a separate successful readback after restart |
| `persistence`, `navigation`, `screens` | [Table probes](../app/src/androidTest/assets/persistence_table_registry.tsv), all eight launcher aliases on the same installed QA build, scoped navigation, keyboard and autofill, UI edits, reopening records and checking database state |
| `finance`, `banking`, `receipts`, `messages` | Transaction and account drafts through recreation, original PNG readback, rejection of PDFs and disguised non-images in shared resources and Soldi, product rows, synthetic bank archives, receipts, subscriptions and notification storage |
| `timers`, `alerts`, `word`, `links`, `gallery` | Random Timer notification taps over an unsaved Soldi transaction, Timer chains, undo, alerts, rapid IME edits, linked values and navigation across seeded modules. Screenshots remain in the guest |
| `places`, `editor`, `visits`, `coverage`, `arrival`, `routes`, `snapshot-route` | Address selection, generated GPS fixes, location registration and retries, real delayed work, a screen-off departure, route transitions and duplicate prevention |
| `maps` | Opening a temporary reference and returning from the signed free OsmAnd 5.5.1 build. The runner verifies its digest, signer, package and version before installation |
| `workflowy` | Saved links with the feature off and on, notifications and alarm recovery after process exit. An offline test activity receives only the exact synthetic URI. This does not sign in or validate the remote service |
| `framework`, `minified`, `shortcuts` | A frozen R8 build exercised through the Android framework and a standalone test package, five repeated cold-start benchmarks and baseline profile generation. Emulator timings cannot predict phone performance |
| `addresses` | Run the opt-in Copenhagen JVM test against the shipped DAR edition. Reconstruct the full set of CSV pages using synthetic row identifiers and check independent Python and Kotlin repacking against the original. This is a replay of the bundled edition |

The standard [Android instrumentation](../.github/workflows/android-instrumentation-ci.yml), [unit tests and lint](../.github/workflows/android-unit-ci.yml) and [backup compatibility](../.github/workflows/backup-compatibility.yml) workflows retain their existing cases. A test skipped in the general run needs a separate positive result where its inputs are available.

### Arrival timing

The `coverage` group waits for Google Play services to register a fence again after a failure, then checks the entry, stay and confirmation prompt on an emulator. The log shows elapsed times relative to the first position inside the fence. The `arrival` group checks a five-minute stay without an initial platform entry. It also supplies an early stay signal in confirmation mode and requires a real one-minute delay, a new position, one question and no visit before an answer.

### Cold starts and background execution

The `shortcuts` group runs five cold launches of each of the five modules and generates a baseline profile. On the isolated benchmark target only, the runner restricts background execution during the cold measurements and cancels pending jobs before AndroidX stops the process. This keeps WorkManager from restarting the app between the stop and the next launch. AndroidX still rejects a running process. The runner restores the background setting before collecting the profile. Location and recovery tests run on separate emulators with their own background work enabled.

### Export measurements and simulations

The `database` and `exports` groups run the [documented workloads](../tools/profiling/auto_export/scenario.md) on Linux and Android respectively. Each environment exercises three sizes, three write rates and three modes (control, plain SQLite, protected SQLite) three times. The job checks all 81 observations and runs the existing replay and summary tools. Each replay must contain 72 combinations of size, rate and scheduling policy. These timelines simulate pending commits. Android also exercises a live import and a short timed export. No cloud drive is contacted.

The separate `runtime` check reads back the exported database for 3, 16 and 48 MiB of synthetic photos and after 25 rapid edits. It checks the total photo size and last edit, then matches the generation on disk to the recorded export. A later commit must have queued more work. In that case the check requires a fresh export to include the newer generation and excludes it from the timing. An additional untimed pass commits an edit after the snapshot and verifies it in the next copy.

## Limits and failure handling

- Only standard GitHub-hosted Ubuntu runners on the public repository are eligible. Device jobs require one disposable Android 15 emulator, an isolated package and synthetic test data. Pixel-only tests, production identities, real credentials, personal backups and licensed service checks stay outside this workflow.
- [GoogleServicesCutoverDeviceTest](../app/src/androidTest/java/com/gernalix/personalhub/GoogleServicesCutoverDeviceTest.kt) requires the production package and provisioned Places and Routes services. Keep those credentials off public runners. [RoutesCredentialStoreDeviceTest](../feature/luoghi/src/androidTest/java/com/gernalix/luoghi/capsules/routedistance/RoutesCredentialStoreDeviceTest.kt) checks storage and recovery with synthetic inputs in the ordinary Android suite.
- [Grouped methods](../tools/ci_optional_suites.py) and [specialized fixtures](../tools/ci_optional_android.py) use explicit selections. Missing methods, unexpected skips and failed assertions fail the job. Raw guest logs, screenshots and database rows are kept off the public console.
- For a failure, open the job for the exact commit and inspect the method, error category and source line. Correct the cause and run the affected group again. Use **all** to verify the complete candidate. Keep builds, emulators and test execution on GitHub.
