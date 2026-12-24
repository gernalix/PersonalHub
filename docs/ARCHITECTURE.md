# PersonalHub architecture

For a change to dependencies or Android ownership, read [capsule boundaries](CAPSULE_BOUNDARIES.md)
first. For live data, use [data authority](#data-authority-and-remote-copy-contract)
and only the applicable import or [schema upgrade](DATABASE_SCHEMA_UPGRADES.md) section.
Historical checks below are not current device or release evidence.

## Data authority and remote-copy contract

The active profile owns its operational `personalhub.db`. The notification
collector owns the separate, device-wide `notifications.sqlite` archive.

- **Room and feature repositories.** PersonalHub owns all writes to the
  operational database. Local History records semantic changes and Undo uses
  the existing domain handlers.
- **SAF export and recovery.** Automatic export publishes verified backup
  copies. The explicit Import flow validates an inbound backup, replaces the
  active database atomically and preserves rollback state.
- **Data Bridge.** The installed app handles signed requests from an authorized
  Fedora client through temporary ADB Unix sockets. It reads the active profile
  and runs supported mutations in Room transactions through feature adapters.
  Those commits feed the ordinary History, invalidation and SAF export paths.
  See [Data Bridge](DATA_BRIDGE.md) for scopes, operations and recovery.
- **Historical copies.** The retired Git Data transport and its optional
  external Obsidian projection are documented for recovery of older copies.
  See [Git Data history](GIT_DATA_HISTORY.md) and
  [Obsidian archive](OBSIDIAN_ARCHIVE.md).

PersonalHub contains no Obsidian exporter. A Fedora-side
  projector may consume the private Git Data repository and render a read-only Markdown vault.
  Obsidian never reads the live Android database, never writes PersonalHub state and must remain
  operationally independent from the app. See `docs/OBSIDIAN_ARCHIVE.md`.

Git connection credentials are device-local Android-Keystore-encrypted connection material, not
application data. They must not enter SQLite, SAF exports, Git payloads, logs or saved UI state.

See also `docs/GIT_DATA_HISTORY.md` for the optional Git-backed semantic history, Time Machine, patch and restore architecture.

PersonalHub contains People, Timer, Places, Substances, WordPulse, Soldi and Sesso. The application package is `com.gernalix.personalhub`.

## Database capsule

For an independent, machine-readable catalog of Room foreign keys, semantic references, JSON edges and runtime tables, see [`DATABASE_RELATIONS.md`](DATABASE_RELATIONS.md) and [`DATABASE_RELATIONS.json`](DATABASE_RELATIONS.json). This is a read-only documentation contract, not a restored Datasette integration.

`:core:database` owns the single canonical data file `personalhub.db`. `PersonalHubDatabase` is the only Room schema owner and assembles the sync journal plus the deliberately exported Room entities and DAOs from `:contracts:database`. Entity/DAO packages remain stable for source and schema compatibility, while their source ownership is no longer hidden inside generic core. Feature repositories and runtimes resolve `PersonalHubDatabase` directly; feature modules do not own Room builders or database compatibility aliases. The timer compatibility adapter borrows the same Room connection; it does not create, version or close another canonical database.

`:contracts:database` is a compile-time boundary only: it contains stable Room entities, DAOs and narrow cross-module query contracts, but no database builder, singleton, repository, UI or feature workflow. Feature implementations depend on this contract and on `:core:database`; `:core:database` depends only on the contract and never on a feature implementation. Soldi workflow/Git code belongs to `:feature:soldi`, and People photo staging belongs to `:feature:supercontacts`. Places protects referenced rows through `PlaceReferenceReader` rather than accessing the Soldi DAO. The root `checkArchitectureBoundaries` task rejects feature-to-feature Gradle dependencies, feature persistence source placed back in generic core and app imports of feature-private data/repository/implementation packages.


Sesso uses the upstream Formhaus wizard and native encounter rows in the shared database. Its domain-specific visibility rules, draft lifecycle and supported references are documented in [SESSO.md](SESSO.md).

## Shared alerts and Places tags

`:core:alerts` owns the cross-module alert evaluator, safe link-only notification tap policy and the optional Tasker broadcast bridge. See `docs/ALERTS.md` for the runtime and integration contract. Timer and Places both adapt their events into this evaluator, but they keep independent tag namespaces: a Timer tag ID is never a Places tag ID even when the numeric values happen to match. Timer keeps its existing snapshot rule representation for compatibility; Places stores its native alert rules in the canonical database.

Places tags are first-class canonical rows in `place_tags` with a many-to-many `place_tag_cross_ref` relation to places. Places alerts can target either one concrete place UUID or a Places-tag query with ALL/ANY matching, and can fire on manual check-in, manual check-out or both. The Places alert engine is invoked only after an explicit check-in/out write succeeds; it never requests location updates and is separate from Android's platform geofence subsystem.

If an alert message consists only of one supported `http://`, `https://` or Workflowy URI, the notification content intent opens that URI directly. Other text keeps the normal PersonalHub destination. Unsafe schemes such as `intent:`, `file:` and `content:` are not auto-opened. The optional Tasker bridge sends `com.gernalix.personalhub.ALERT_FIRED` explicitly to Tasker's package, so no generic broadcast leaks alert contents to unrelated apps.

## Shared cross-feature platform services

Cross-module mechanics that would otherwise drift between feature capsules are owned once:

- `:core:alerts` owns Android notification/alarm plumbing through `HubNotificationPlatform` and
  `HubAlarmPlatform`: notification permission checks, channel creation, immutable
  `PendingIntent` flags, posting/cancellation and common alarm scheduling/fallbacks. Feature
  modules still own *when* an alert/reminder should fire, its domain text and any genuinely
  specialized behavior such as Timer full-screen alarms.
- `:core:location` owns saved, Google and Android suggestion providers, the
  [offline street address index](../core/location/ADDRESSES.md) and radius estimates.
  The user saves places explicitly. The feature owns per-profile tags, geofence
  registration for active saved places, notification choices and visit transactions.
  The existing OsmAnd bridge displays maps. Archive retains places with visit history.
- `:core:hub-context` owns `HubSearchQuery`, `HubSearchEngine` and the canonical saved-search
  store. Feature `HubEntityAdapter.search` methods remain bounded domain providers; cross-module
  filtering, ranking and saved-query representation are shared.
- `:core:ui` owns only genuinely generic presentation primitives and user-facing time
  conversion/formatting. Persistence/UTC codecs remain with the data contract that defines their
  semantics.
- `HubDeepLinkContract` is the sole constructor for `personalhub://` module/feature routing
  URIs. Feature code must not hand-build scheme/authority/path strings.

These cores are infrastructure seams, not feature owners. They must never contain module-specific
business rules merely to reduce line count.

## Android feature runtime ownership

Each feature owns its Android runtime declaration in its own library manifest: Activities, receivers, providers, services, feature-specific permissions and its stable `com.gernalix.personalhub.shortcut.*` public alias. The host manifest declares only host/core components and therefore does not need to know feature implementation class names. Home navigation, pinned shortcuts and static shortcuts all target the same stable aliases. `checkArchitectureBoundaries` rejects host-manifest feature components, private feature class names embedded in host Kotlin and host imports outside the direct `.api`/`.hub` surfaces.

## Screen capture

PersonalHub allows screenshots throughout the app, including Database, Sex,
Notifications, History, dialogs and cross-module results. The app does not set
secure window flags. Profile boundaries, masked input, export and backup
protections are independent. Older QA notes describe the policy at the time.

## Shared tags, facets and cross-module linking target

The target architecture for reusable tags, facet-style semantic selection and bidirectional cross-module links is specified in `docs/TAGS_FACETS_LINKS.md`. It builds on the existing Hub Context Graph rather than introducing a second relationship graph. The specification keeps canonical entities/events distinct from tags, uses namespaced tag vocabularies with optional explicit global tags, and requires independent Timer tag scopes for Now, Events and Since When.

## Hub Context Graph foundation

The neutral Hub layer stores stable bindings to canonical module records and N-ary Context membership; it never copies canonical labels or domain records. A Context has at least two members and may contain any number of members, including multiple records of one kind. The `(context, entity, role)` key prevents accidental duplicates while permitting the same record in distinct semantic roles. Optional Context Types and their ordered fields are user data with module/kind or capability constraints and bounded or unbounded cardinality; an ad-hoc Context has no type.

`:core:hub-context` owns the registry and query/repository behavior and imports no feature implementation. Modules later implement the batched `HubEntityAdapter` contract for existence, lifecycle, summaries, search, navigation and optional creation; the app composition root supplies adapters. Indexed queries cover forward/reverse lookup, all-members intersection, related entities and facets without loading the full graph or resolving labels one by one.

Deleting a Context cascades only its membership rows. Removing a member that would leave fewer than two is rejected. Canonical archives update binding lifecycle without removing history. Canonical deletion removes an unused binding, but a referenced binding becomes an explicit `DELETED` tombstone so historical Contexts never disappear silently.

Original identifiers, relationships, epoch timestamps, UTC strings, timer snapshots/history and configuration rows are retained. WordPulse's session table is `wordpulse_sessions` to avoid collision with timer `sessions`. WorkManager's own scheduling database is operational metadata, not a feature data store.

`people_photos` stores one BLOB per contact photo field, with foreign keys to the person and field, the original reference, MIME type, SHA-256, and timestamp. Cropped photos are transient until attached in the same transaction as their contact. The original reference is provenance and a lookup key; display reads the BLOB. Missing original files can be explicitly accepted by the offline builder without generating replacement images.

## File import and automatic export

Settings owns the **Database and backup** screen and the SAF folder picker. The folder contains
`personalhub.db`, `personalhub-<profile-id>.db` for other profiles, and `notifications.sqlite`.
Inactive profiles are copied without switching the active profile. Importing a missing profile
retains its original ID, so notification-to-person mappings continue to resolve. Replacing the
notification archive is a separate, explicit action with a validated local recovery copy.

PersonalHub exports the profile database, including contact photo BLOBs, settings in
`hub_preferences` and the original bytes of [Soldi photos](FINANCE_PHOTOS.md), including
photos captured from HTTPS. Previously linked documents retain their references and stored
bytes. Once captured, a file can be recovered without the original provider. If an uncaptured
document is unreadable, publication fails and the preceding verified copy is preserved.

Widget selections are kept in the profile backup. A restored selection can be used with its
original launcher ID on the same installation. A new installation must configure the new
launcher IDs. Credentials, Android grants, the WorkManager database, diagnostics and derived
caches remain device-local. Workflowy integration configuration stays outside this backup.

An in-place update must preserve every existing home-screen widget. Keep the provider component
names and the installation and profile binding keys stable. `ProfileWidgetProvider` refreshes
the launcher's existing IDs on package replacement and boot. It processes launcher ID remaps
before updating the new IDs. `WidgetRuntime` retries on foreground and profile handoff. Refresh
must never execute an action. Each widget confirms a tap only after it can read the matching
committed data. A Substances tap also requires a History event for the same intake. The
[upgrade checks](../README.md#widget-upgrades) exercise every installed provider across consecutive
releases and keep a second set of widgets from the oldest public release.

Import copies the selection to staging and verifies the SQLite header/version, complete table/column/PK/FK schema, required indexes, allowed dirty triggers, quick check, foreign key check and photo SHA-256. The writer gate drains active transactions, checkpoints WAL, saves a durable pre-import copy, closes Room, replaces the file by atomic rename, clears old sidecars and verifies reopening. A journal permits automatic rollback after interruption. A separate foreground relay process restarts the application graph after success. Old writers remain suspended until that restart.

The pending journal points to the only rollback copy that must survive an interrupted import. Startup recovery uses it before deleting the journal, then removes it and any older unreferenced `personalhub-pre-import-*.db` files. A completed import likewise removes its verified, now-unused copy. Cleanup never removes a copy while a valid pending journal names it.

Persistent SQLite triggers increment `hub_generation` inside the modifying transaction. Rollbacks do not advance it. This covers every Room DAO and timer compatibility write. A short process-local check schedules a debounced WorkManager job; periodic recovery and application startup recover unexported commits after process death. Operations serialize. Export excludes writers while checkpointing and taking a standalone snapshot. The SAF temporary file is read back and checked byte-for-byte before publication; the previous verified file is retained until the replacement passes readback. Failed exports remain dirty and retry. Export status is stored outside the data DB to avoid a dirty/export loop. Android force-stop and revoked/inaccessible SAF access necessarily delay recovery until the application can run and the folder is available again.

## Version and module shortcuts

`NV.txt` at repository root is the sole source of truth for `versionCode` and `versionName`. Each new version integrated into `main` advances NV by exactly one, even when no APK is distributed. Follow [NV, packaging and release](AGENT_WORKFLOWS.md#nv-packaging-and-release) for candidate revisions and concurrent integrations. The canonical final debug artifact is exactly `<version>.apk`; versions are never generated from time or Git state. The Home heading stays `PersonalHub` and displays only the small numeric version at bottom-right.

Static launcher shortcuts route directly to feature-owned public aliases for People, Timer, Places, Substances, WordPulse, and Soldi using the `personalhub://module/<feature>` URI. The Home grid and pinned shortcuts use the same aliases, so the host never needs the private feature Activity class names. They preserve the current single-database import/export shell and include no migration destination. Home `Settings → Home shortcuts` exposes the same six modules as official pinned shortcuts, reusing their vector icons and detecting an existing pinned static or Home shortcut before requesting another. Pixel Launcher intentionally shows only four static items in the long-press menu; WordPulse remains available through Settings for pinning to Home.

## Building the real database offline

Use `tools/build_personalhub_db.py --help`. Inputs must be coherent original-app exports or SQLite online-backup snapshots, including all relevant WAL changes. Never pass an unchecked live file. The target schema comes directly from Room's checked-in schema JSON; the same JSON is packaged as an application asset for validation.

Required arguments: `--people`, `--timer`, `--timer-sync`, `--places`, `--substances`, `--wordpulse`, `--photos-dir`, `--output`. `--people-preferences` accepts the original supercontacts_home.xml read-only extraction. Timer user settings use the existing ui_prefs_mirror row directly; people home preferences use hub_preferences. Both are canonical rows and trigger autoexport. `--allow-missing-photos` is an explicit exception for unavailable original files. Existing outputs are never overwritten. No domain seed or fixture rows are generated. The companion validation JSON records source hashes, per-table schemas/counts/latest timestamps, exact source-to-target row comparisons, photograph results, target integrity, size and hash. Personal data and recovered files must stay outside Git.

## Historical initial-import validation

The following five-module migration checks describe the historical initial-import baseline, not current device selection or release acceptance. Current QA follows `AGENTS.md`, the current MegaVault PersonalHub specialist protocol and the applicable Android QA skill; physical-device guards and pre/post notification requirements remain mandatory. Source documentation changes require no APK build, NV increment or device access.

That baseline used the installed `android-emulator-qa` skill with ADB UI hierarchy, screenshots and logcat. `GlobalDatabaseInstrumentedTest` runs only on an emulator with the isolated `PersonalHubQA` SAF folder. It tests committed add/edit/delete for all five modules against SAF readback, concurrent preference writers, unchanged-setting deduplication, rollback generation behavior, multiple new photo BLOBs and cascade deletion, rejected invalid imports, and full-table rollback after a Room reopening failure. The fifteen module writes are device instrumentation against the canonical database, not fifteen UI automation scenarios. UI import, module display, restart and export/reimport are separate device gates.

Feature interfaces and business logic remain in their owning [capsules](CAPSULE_BOUNDARIES.md). Cross-feature location lookup uses the shared `:core:location` contract and providers described above. The timer's snapshot JSON and relational projections preserve the original semantics in the canonical database. English is the only supported app language, including transfer screens. See [App language](AGENT_WORKFLOWS.md#app-language).

## Verified recovery 731684

The final acquisition cutoff was 2026-09-03T03:20:44Z. Native exports were used for People, Timer, Places and Substances; coherent read-only `run-as` snapshots supplied WordPulse and the timer sync queue. Substances and WordPulse were refreshed when their original data changed during QA. Native sources with accessible sandboxes were compared with coherent live snapshots. Luoghi was not debuggable, but its complete readable native export matched its manifest hash and size.

Copied source rows: People 2,753; Timer 3,631 plus 1,119 sync rows; Places 1,068; Substances 2,745; WordPulse 24,208. Every source row value, primary key and timestamp was compared after conversion. Photo references: 40; BLOBs recovered and hash-verified: 37; three unresolved references were explicitly waived by the user. Two People home preference keys were recovered separately. The builder was run twice with identical output hashes. No private data or screenshots are checked into this repository.

API 36 Pixel 8a emulator QA covered native SAF import and automatic foreground restart, all five module screens, real contact photographs, all committed module mutation types with autoexport readback, corrupt/incompatible inputs, post-replacement failure rollback, concurrent writes, and full database equivalence through export/reimport. The final source and round-trip export matched across all domain and generation tables and SQLite sequence values. Original Pixel applications remained read-only. See the generated private validation report for the final artifact path, per-table evidence and source hashes.

## Retired Datasette integration

PersonalHub previously included optional Datasette synchronization and an embedded read-only explorer. That integration has been removed from the current app and is not a data, backup or recovery path. External Datasette5 services and their data are maintained separately from the PersonalHub app.

## Soldi module (741295)

PersonalHub v13 added Soldi as a sixth native module without importing a standalone Soldi database. That data-migration restriction remains: no legacy finance database is bundled, opened, attached or imported. Later Soldi iterations superseded the original v13 prohibition on receipt/image handling: the current module has local receipt OCR, generic transaction attachments, and transaction-photo presentation while preserving `personalhub.db` as the only writable database.

The finance capsule owns the canonical finance tables, including products, titles, chains, stores, transactions, tags, accounts and `finance_attachments`. Purchase transactions reference reusable products; general income/expense titles have a separate catalog so salary or transfers do not become products. Chain and tag names are reused after trimming, with exact uniqueness to avoid merging different products or merchants by guesswork. Stores attach finance attributes to the existing `places.uuid`; there is no parallel place catalog. Foreign keys protect referenced products, chains and Places.

Transactions support creation, reading, editing, deletion, notes, tags, currency, date, product selection and external attachments. `finance_attachments` stores references and metadata only; full photos/PDFs are never inserted into SQLite as finance BLOBs. Local images use persisted SAF `content://` URIs and remote images use provider-agnostic URLs. Receipt OCR remains a separate local-first import flow. See [FINANCE_PHOTOS.md](FINANCE_PHOTOS.md) for the photo-storage, thumbnail and future visual-search contract.

New UI uses the finance capsule rather than accessing other modules or database internals. All writes use the shared Room transaction/writer gate; the existing generation and sync triggers cover all seven new tables independently. SQLite can inherit Room's outer `OR ABORT` into triggers, so the sync journal now guards its INSERT with NOT EXISTS instead of depending on inner OR IGNORE. Version-3 export validation retains the exact older trigger definition; opening/upgrading installs the new form. No new network or export pipeline is introduced. The unrelated legacy boundaries documented above remain unchanged.

QA uses an explicit `.qa` application-id suffix, selected through `-Ppersonalhub.testBuildType=qa`, and the existing canonical signature. The narrowly scoped `FinanceInstrumentedTest` refuses the real application package and requires the `PersonalHubSoldiQA` SAF folder. Synthetic writes verify persisted CRUD, deletion journal entries and automatic validated SAF readback. JVM tests cover shared dimensions, foreign keys, exact decimal/date conversion, transaction rollback, provenance flag, empty finance initialization and preservation of existing PH rows across the schema upgrade. Original Soldi data is never an input to these tests.

Verification for this change: debug v13 and the isolated QA variant built successfully; finance/migration, shared sync-journal and application unit tests passed. Pixel 8a QA exercised synthetic create/update/delete, reopen persistence, automatic SAF readback with FK/integrity validation, and sync tombstones. UI checks covered Home → Soldi, editing a synthetic amount, process restart, product catalog, return to Home and the existing Places first-run screen. There was no QA-package crash. The host emulator terminated with SIGSEGV before boot, so device evidence is from the isolated Pixel QA package; both QA packages were removed afterwards. The real PH installation remained v12 and no Soldi records were imported. APK v13 is the resulting build artifact, not a claim of production-device installation.

## Finance accounts and exchange (684213)

Application v14 / Room 5 adds required account references, derived per-currency balances, reconciliation and canonical product UUID/FK preservation. See [FINANCE_EXCHANGE.md](FINANCE_EXCHANGE.md) for the accounting rules, localized date/time pickers, local suggestions, dedicated finance-only Git exchange and conservative conflict rules. The earlier v13 editor-offset description is superseded by readable local date/time pickers; persistence remains UTC.


## Salute as an independent project

Salute remains an active, independent project in `gernalix/salute`, with its own database, clinical provenance rules and ingestion pipeline. PersonalHub is not a consumer of that repository and does not store clinical data in `personalhub.db`.

The current PersonalHub runtime has no Salute/Health feature, downloaded Salute database or health projection. People, Places, Substances and Soldi retain their existing PersonalHub responsibilities without an implicit connection to Salute.

The historical schema-20 health domain was removed in schema 21. See [DATABASE_SCHEMA_UPGRADES.md](DATABASE_SCHEMA_UPGRADES.md) for the external migration and rollback-backup requirements, and [Obsidian archive](OBSIDIAN_ARCHIVE.md) for the historical projection boundary. This separation does not archive the Salute project.

## Google Play subscriptions capsule

Soldi owns subscription parsing, the SQLite catalog, OAuth/archive transport and UI in
`capsules.playsubscriptions`. `PlaySubscriptionsCapsule` is the internal entrypoint for
the Soldi screen, reminder schedule and background execution. The existing finance
scheduler retains alarm/notification plumbing. `PlaySubscriptionWorker` keeps its
original fully qualified class name as a thin adapter so persisted WorkManager jobs
continue to resolve. Database namespace, subscription keys and work names stay stable.
The Chrome loopback exporter remains an independent host CLI in `tools`; it shares
no tokens or credentials with the Android runtime.
