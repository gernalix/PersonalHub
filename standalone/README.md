# Independent apps

This Gradle build provides a complete local settings screen shared by separate Android applications. Each product is an independently installable **settings host**. Domain screens, production identities, signing and real account data are outside this build.

Each app supplies a name, application ID and version in `apps/<product>/product.properties`. The app template, shared UI and storage have one implementation. Each process owns its own files, Android permissions, work queue and preferences. Installing or uninstalling a sibling app is never required.

- `:storage` owns SQLite profiles, isolated writes, revision tracking, history, validation and reversible replacements.
- `:backup` owns the SAF tree grant, scheduled and manual publication, encryption, receipts, retention, restore and optional monitoring.
- `:settings-ui` owns the screens, dialogs, shortcuts and opt-in contracts.
- `:personal` is a dependency of the personal flavor only. No service is activated without a working product adapter and explicit opt-in.
- `:qa` provides synthetic UI and database tests and is never packaged into a product.

Use the Gradle wrapper, JDK 21, Android SDK 37.1 and build tools 36 on public GitHub Actions standard hosted runners. `bash ci/build.sh` exercises the shared tests and produces disposable QA APKs and unsigned Play bundles. `bash ci/emulator.sh` runs the instrumented checks on a clean Android 15 emulator. Neither step publishes packages or includes private data.

The distribution includes pinned kage sources and their licenses in `third_party/kage`. The settings use English resources. The current identifiers and versions are provisional. Release signing and store publication are separate tasks.
