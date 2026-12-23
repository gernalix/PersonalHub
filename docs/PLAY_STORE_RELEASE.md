# PersonalHub Google Play release

This document describes the canonical Google Play distribution path. It is intentionally separate from the private/full PersonalHub build.

## Choose the release check

| If checking… | Read | Required evidence |
| --- | --- | --- |
| Which build and permissions | [Variant](#distribution-variant), [manifest surface](#play-policy-surface) | The actual merged Play manifest, not the private APK manifest. |
| Signing or an installed test artifact | [Signing roles](#signing-continuity-and-play-app-signing), [local release gate](#local-release-gate) | An exact signed AAB and derived APK from that same bundle; never replace an incompatible data-bearing installation. |
| Privacy, declarations or publication | [Privacy](#privacy), [Console work](#play-console-work), [dated obstacles](#publication-obstacles--verified-november-15-2026) | Recheck current policy, account and public URL. Local preparation is not Console acceptance. |
| Foldable layout or asset size | [Adaptive quality](#adaptive-quality-and-foldable-listing-april-2027), [artifact sizes](#local-artifact-sizes) | Device behavior and synthetic screenshots are separate from static checks and size. |

## Distribution variant

Google Play uses the `play` build type.

```bash
./gradlew --no-configuration-cache :app:bundlePlay
```

Expected bundle output:

```text
app/build/outputs/bundle/play/app-play.aab
```

The `play` variant inherits the optimized/minified `release` configuration and uses the same application ID, `com.gernalix.personalhub`. Explicit Play artifact tasks use `FEDORA_ANDROID_PLAY_SIGNING_ENV`. Private/debug artifact tasks continue to use `FEDORA_ANDROID_SIGNING_ENV`. Follow [1Password in MegaVault](https://github.com/gernalix/MegaVault/blob/master/ai/MEGAVAULT_PROTOCOL.md#ingresso-operativo-per-ogni-login) for access. Run Play builds separately because mixed Play/private signing commands fail closed. Signing credentials and keystores must never be committed.

PersonalHub development, packaging, review and integration run directly in authorized environments under the [project workflow](AGENT_WORKFLOWS.md). Public GitHub Actions verify the unsigned Play bundle without signing credentials or uploads. The `-Ppersonalhub.allowUnsignedPlayBundle=true` opt-in runs only the unsigned Play packaging preflight. Use the signed upload artifact for release. APK, install, connected-test, generic build/assemble and other signing-sensitive tasks still enforce their own signing gates.

The normal private `release` build remains available separately.

## Play policy surface

The Play-specific manifest overlay removes capabilities that are not required for the store-distributed core experience and would otherwise create elevated policy/review surface:

- background location;
- call-log access;
- phone-state access;
- draw-over-other-apps;
- full-screen-intent permission;
- call-state/overlay receivers tied to those capabilities;
- the background geofence receiver.

Foreground approximate/precise location remains available for user-invoked location functionality. Exact scheduling continues to use `SCHEDULE_EXACT_ALARM`, which is user-controlled, rather than the restricted `USE_EXACT_ALARM` permission.

The merged Play manifest checked on November 15, 2026 targets Android API 37. New Play releases use Android App Bundles (`.aab`). Passing the local manifest validator does not establish Play policy acceptance.

### Adaptive quality and foldable listing (April 2027)

Google's November 18, 2026 announcement requires Tier 3 adaptive quality for
foldables and three foldable screenshots starting April 2027; new apps and
updates must target API 37 starting August 2027. PersonalHub already targets
37; keep that invariant in the merged-manifest check. The local manifest gate
also rejects declarations that restrict resizing, aspect ratio or orientation.
Those static checks do **not** prove adaptive runtime quality.

The primary Compose hosts (Home, Timer, Places and map viewer, Substances,
People, Money, WordPulse, Notifications, counters, tags, resource and database
screens) handle size/orientation and keyboard configuration changes directly:
Compose remeasures the content instead of recreating the Activity for those
changes. WordPulse's native capture field is measured by its Compose
AndroidView; density, locale and theme changes retain Android's normal
recreation behavior. This follows the Android
[configuration-change guidance](https://developer.android.com/guide/topics/resources/runtime-changes).
It is not a replacement for saving UI state on unavoidable recreation:
Timer now also saves its selected tab, open session editor, draft fields,
tag selections and edited timestamps. Other flows must still be verified
on real configurations, including native input and focus.

Sources: [announcement](https://developer.android.com/blog/posts/google-play-adaptive-quality-standards),
[Tier 3 checklist and tests](https://developer.android.com/develop/adaptive-apps/quality-guidelines/adaptive-app-quality/tier-3),
[official capture instructions](https://developer.android.com/google/play/requirements/screenshots-android-cli).

Before declaring readiness, on the intended Play build verify:
- Full usable window in portrait, landscape, unfolded/folded, split-screen and
  resized windows without clipping/letterboxing or inaccessible controls.
- Scroll, navigation, draft text, keyboard/focus and applicable media state
  survive rotation, fold/unfold and combined configuration changes. Exercise
  Home and critical flows in Timer, Places, People, Substances, WordPulse,
  Money, Notifications, settings and History. Do not save/cancel or duplicate
  records just because the Activity is recreated.
- Multi-window focus/resume, background UI updates and applicable exclusive
  resources; basic keyboard, mouse/trackpad, stylus and text input; camera or
  media projection only where applicable. Record real outcomes or justified N/A.
- Capture **real app UI** using an isolated synthetic-data profile, not the
  personal Pixel data. Keep 2..8 phone screenshots per listing locale; add
  3..8 foldable RGB PNGs to
  `fastlane/metadata/android/{en-US,it-IT}/images/foldableScreenshots/`:
  one square 1:1 inner (e.g. 2106x2106), one 4:3 inner (2688x2016), one 10:16
  portrait outer (1260x2016); optional 16:10 outer. Validate all assets with
  `python3 tools/check_play_listing.py`; a missing foldable set fails this
  readiness gate even before Google's deadline. Geometry validation cannot
  verify screenshot authenticity, language, data privacy or Console acceptance.
- Foldable profiles require explicit authorization under the current
  PersonalHub Android testing rules. Use an approved real foldable or the
  official 1:1 and 4:3 emulator profiles only after authorization; do not
  substitute stretched phone images. Preserve real device data, do not
  install over an incompatible certificate, and retain QA evidence separately.

**Checkpoint (November 26, 2026):** Fedora, JDK 21. Local QA and signed,
minified Play packages built successfully. The Play manifest validator checked
target API 37 and restrictions on window resizing, aspect ratio and
orientation. The merged manifest keeps the standalone Alerts activity private.
The host validators and architecture check passed.

On the isolated official 1:1 and 4:3 foldable profiles (Android 36), the QA
Timer test verified that an open session draft survived rotation and Activity
recreation. Native WordPulse input preserved the exact typed draft after
rotation, folding and unfolding without a submission. The profile hardware,
posture, rotation and panel dimensions were read from the emulator during
these checks. QA evidence is stored in the local PersonalHub QA history.

The signed Play APK produced screenshots of WordPulse (1:1 inner), Alerts
(4:3 inner) and Home (10:16 outer) with each listing locale active and only
synthetic app state. The listing validator verifies the two sets of three PNGs.
Some labels in the Italian captures use existing English strings from the app.

**Next action:** complete the remaining Tier 3 checks, including split-screen,
resized windows and the other module flows listed above, on the intended
release build. Play Console acceptance and asset upload are separate steps.

### Android 17 location-button policy

Because PersonalHub targets API 37, keep the Android 17 foreground-location minimum-scope policy on the release checklist. Google has announced that transactional one-time precise-location use cases on apps targeting Android 17+ must move to the Android location button; enforcement is scheduled for January 27, 2027, with the precise-location Play declaration becoming available in November 2026.

The announced enforcement date is a future deadline as of this November 15 analysis, not proof that the current app or declaration has been approved. See the [current Google minimum-scope policy](https://support.google.com/googleplay/android-developer/answer/17033915). Before that deadline, either:

- migrate transactional precise-location actions to the Android location button and use the corresponding manifest restriction; or
- retain standard `ACCESS_FINE_LOCATION` only if PersonalHub has a core persistent precise-location use case that can be justified in the Play declaration.

Do not reintroduce background location merely to avoid this migration.

## Privacy

Currently configured privacy URL:

https://github.com/gernalix/PersonalHub/blob/main/docs/PRIVACY_POLICY.md

Settings opens this URL, but an anonymous check on November 15 returned HTTP 404 because the repository is private. It is therefore not a usable public privacy policy. Publish the reviewed policy at an active public, non-geofenced HTML URL without exposing the repository, then update `app/src/main/res/values/play_store_strings.xml` and the Console field and verify access without authentication. No replacement destination or public publication has been configured by this analysis. Keep the policy and Data safety answers synchronized with the exact Play variant.

## Local packaging checks

The public workflow and authorized local hosts can run these unsigned checks.

- compile/analyze the `play` variant through `lintPlay`;
- merge the Play manifest;
- build the actual minified/shrunk Play AAB without signing secrets;
- verify that restricted permissions/components are absent from the merged Play manifest;
- verify package and target-SDK invariants;
- verify that exactly one readable AAB is produced and that it stays below the repository's 200 MiB preflight ceiling;
- inspect bundled 64-bit native ELF load-segment alignment for 16 KiB compatibility and require AGP 8.5.1 or newer for packaging; native dependencies must pass this gate.

Use `:app:lintPlay`, `:app:processPlayMainManifest`, `tools/check_play_manifest.py`, `tools/check_play_listing.py` and `tools/check_play_bundle.py` as applicable to the artifact being prepared. Run relevant unit/integration checks locally and distinguish PASS_LOCAL from remote CI. A manifest/listing pass alone does not imply a newly built AAB passed signing, native alignment or device checks.

Do not upload signing secrets to CI. An unsigned preflight AAB is not the release artifact uploaded to Play.

## Local artifact sizes

The reference files under `docs/artifact-size/` contain only aggregate byte counts by package component.
`play.json` describes an Android App Bundle and `private.json` describes an APK. Compare like formats.
The size tool warns on growth of at least 3% or 2 MiB, whichever is larger. The 200 MiB Play limit
remains a separate hard check. Keep actual packages, signatures and release records out of Git.

## Signing continuity and Play App Signing

Google Play App Signing is mandatory for new Play apps. Before the first production upload, decide the certificate strategy deliberately. PersonalHub’s existing private/sideload certificate has subject `CN=Android Debug`. It is preserved for installed private builds and must not be used for Play upload. A dedicated production upload key is held by `FEDORA_ANDROID_PLAY_SIGNING_ENV`; its encrypted PKCS12 backup is included in that vault entry. The public upload certificate is held under `~/.local/share/personalhub-release/keys/play-upload-certificate.pem`.

The upload certificate is distinct from Google’s app-signing certificate. Review the latter in Play Console and register it with any certificate-restricted Google APIs before testing a Play-installed release. Existing sideload installations cannot be assumed to accept a Play update with a different certificate. Never uninstall or clear a data-bearing installation to force an update: preserve/export and verify a separate migration plan first. No installed private signing identity has been rotated.

The local release gate records the current signing certificate identity without exposing private key material so it can be compared with the Play App Signing setup.

## Local release gate

The final signed release gate requires local resources and therefore is intentionally not done in GitHub-hosted CI:

1. inventory current branches/worktrees, preserve other writers, and integrate and verify the intended source locally;
2. verify the dedicated Play upload signing material without printing secrets;
3. build `bundlePlay` once with the dedicated Play upload identity;
4. inspect the produced AAB/manifest and verify the upload signature with `python3 tools/check_play_signing.py app/build/outputs/bundle/play/app-play.aab --certificate ~/.local/share/personalhub-release/keys/play-upload-certificate.pem`;
5. derive an APK set using `tools/build_play_apks.py` (the verified AAB, bundletool jar, public certificate, output and `--universal` or `--device-spec` are required); passwords are retrieved only through the Play vault reference and passed via temporary 0600 files under the private runtime directory, never argv. Test that derived artifact on an explicitly authorized target. An emulator, when authorized, must use `tools/android_emulator_control.py` and its returned serial. The physical Pixel remains the reference and requires identity verification plus exclusive-use pre/post notifications. Never replace or clear a data-bearing incompatible installation to force a test;
6. retain the verified AAB and checksum for Play Console upload.

Execute this gate on the authorized Fedora runtime, where canonical signing material and the Android SDK are available. Keep a stable process/log handle for the build; a collection timeout is not a reason to restart it. Emulator startup and device selection follow `docs/ANDROID_EMULATOR.md`.

Store text and graphics: `fastlane/metadata/android/{en-US,it-IT}`. Validate them with `python3 tools/check_play_listing.py`. Declaration preparation and SDK handling: [PLAY_DATA_SAFETY.md](PLAY_DATA_SAFETY.md). These files are preparation artifacts, not Console acceptance.

## Play Console work

Play Console administration is separate from repository readiness. Before publishing, complete the current Play Console forms and assets as applicable, including:

- store listing text and graphics;
- Data safety, including the actual external SDK/service behavior (local-only processing alone is not off-device collection);
- Financial features declaration for personal bookkeeping and read-only reconciliation;
- Health apps / Health Connect declarations for optional read-only sleep access;
- notification-access disclosure and consent, including configured archive exports;
- privacy-policy URL;
- content rating;
- target audience/content declarations;
- ads declaration;
- app access instructions if any feature becomes access-restricted;
- Play App Signing setup and certificate review;
- any permission declarations Play Console requests for the uploaded bundle.

Do not claim a policy declaration is complete until Play Console itself accepts it.

Signing passwords are fetched once per signed Gradle invocation, for app and
benchmark together, without a legacy-file fallback. The existing encrypted
keystore stays in its specialist 0600 custody; its path and alias come from
the vault. Use `--no-configuration-cache` for signed tasks. Vault edits take
effect on the next build; they do not change the keystore passwords by themselves.
Existing unsigned preflight and ephemeral instrumentation switches retain their technical restrictions; they do not override the local-only decision.

The isolated GitHub APK smoke retrieves `FEDORA_GITHUB_ENV/GITHUB_TOKEN` for each
GitHub CLI child. For final APK delivery, follow the
[Personal Hub Telegram procedure](AGENT_WORKFLOWS.md#nv-packaging-and-release).
