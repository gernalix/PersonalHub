# PersonalHub — procedure specialistiche (caricamento mirato)

Tutte le verifiche di codice di PersonalHub si eseguono esclusivamente su
GitHub Actions, con runner ospitati, accesso in lettura e dati sintetici.
Questa regola prevale sui comandi locali nei vecchi esempi e runbook.
Non pubblicare dati personali, log di dispositivi reali, segreti,
indirizzi di servizi privati o APK di distribuzione personale.

Questo documento raggruppa le regole operative per dominio. Va letto solo nelle sezioni che riguardano il task. In caso di conflitto, prevalgono la richiesta corrente e le regole di sicurezza dell’AGENTS.md alla radice.

## Operating flow and architecture

- Nuove richieste su PersonalHub sono in italiano naturale: nessun Pn, Batch o PROMPT_ID a sei cifre obbligatorio. Riusa la stessa chat di sviluppo per bug/feature compatibili, senza creare worker concorrenti che scrivano sullo stesso ambito. Usa un GOAL nativo solo quando serve continuita' su molte iterazioni; modello e reasoning rimangono impostazioni native.
- Segui le regole di sicurezza in questo AGENTS.md e, SOLO per il dettaglio specialistico richiesto, `ai/personalhubdoc.md` del repository MegaVault verificato, `docs/ANDROID_EMULATOR.md` e il flusso Git locale descritto in `docs/PROJECT_MEMORY.md`. C2/C3 restano archivi vietati. Non introdurre nuovo orchestratore, registri o passaggi Web->Desktop manuali.
- For code localization, search `.codex/CODE_MAP.tsv` first using the user's feature/concept/alias and open only the matched primary/related paths. Treat the map as routing hints, not source of truth. Use narrow symbol/path search next and repo-wide search only when the indexed targets are missing, stale, or insufficient.
- Resolve uncertain filenames with scoped `rg --files` and the code map. For a Kotlin consumer scan, use the workflow inputs below. A symbol can live in a differently named file. Do not construct package paths or globs from a class name. Keep independent reads separate so one missing path does not suppress other evidence.
- Prefer a contextual patch for edits to existing documents. In a multi-file script, bind each destination to its own source text; do not reuse a content variable after changing the destination path. Append-only notes must preserve the existing document exactly. Before committing, inspect the actual diff for every edited document, including deletions: `git diff --check` checks whitespace, not whether the right content survived. Investigate an unexpected replacement or deletion before publishing; preserve unrelated uncommitted edits when recovering from a mistake.
- On continuation, read the saved next action and current constraints first. Distinguish completed interruptions (with their evidence) from active requests; do not replay an already closed incident or old annotation without new evidence. When inspecting another chat, retain goal changes as well as turns, preserve pagination/coverage and report missing or truncated evidence explicitly. `read_thread` accepts at most 10 turns per page; a completed turn is not proof that its current goal is complete.
- In a retrospective inventory, give every mandatory item its originating user request, approved decision or current acceptance/protocol requirement. Keep requested work, subsequently approved agent proposals, optional improvements and coverage gaps distinct. Missing evidence does not by itself prove a defect or an unfinished implementation. Preserve qualifiers such as "only if requested", "not demonstrated necessary", cancellation and supersession when carrying an old row into a new plan; a coverage gap becomes a completion gate only when the actual scope requires it. Attribute an agent-selected priority to the agent, not to the user. If the originating requirement cannot be found, mark that provenance unknown instead of inventing a blocker.
- Le [verifiche](../README.md#checks) sono obbligatorie sullo SHA candidato. Mantieni integrazione Git serializzata e protezioni dei branch. Nessuna PR come coda, auto-merge o repo-integrator.
- For public Kotlin, DAO, constructor and schema-facing changes, select **Android tooling and migrations** in Actions on the task branch. Use the optional `symbol` input for each exact public literal and `forbid` to reject a removed or renamed literal. Use only public source identifiers. Review the returned paths and modules and update each caller. Narrow broad matches. Inspect changed signatures even when a name still exists. Require the targeted gate and the hosted compilation and tests for the final commit. Use compiler evidence to narrow corrections.
- Keep `.codex/CODE_MAP.tsv` compact and semantic: update only rows whose feature ownership, important symbol, path, or targeted test materially changed; never turn it into an exhaustive class/function inventory.
- Treat every `:feature:*` module as an implementation capsule. The `:app` composition root may import feature code only through explicit direct `.api` or `.hub` packages; nested implementation packages remain private. Features must not depend on or directly import another feature implementation; contracts must remain implementation-free; core must never depend on a feature. Each feature owns its Android Activities/receivers/providers/services and public shortcut alias in its own manifest; the host manifest must never declare a feature implementation component or embed private feature Activity class names. Require the Architecture workflow after any change to module wiring, public integration entrypoints, persistence ownership, manifests, or feature package boundaries.


### Controlli della capsula di progetto

1. Dal worktree usa `mv-workflow plan --base origin/main` per vedere la copertura. Esamina le modifiche prima di pubblicarle, compresi file nuovi, segreti e dati personali.
2. Pubblica il candidato con push ordinario su `task/**`. Tutti i workflow partono su quel ramo e su `main`. Se manca una prova, usa il workflow pertinente su GitHub e osserva la stessa esecuzione fino alla conclusione. Correggi un errore alla fonte.
3. Sul worktree pulito, `mv-workflow check --mapped --base origin/main` e le selezioni della capsula leggono soltanto i risultati tramite `python3 -B tools/github_checks.py`. Servono Git e GitHub CLI con accesso in lettura. Non avviare test, lint, Gradle, browser di prova o emulatori su Fedora o in Codex Cloud. Se manca un esito rimani in attesa o segnala il blocco.
4. Integra solo il commit verificato. Se la base cambia, pubblica il nuovo candidato e attendi i suoi risultati. Verifica gli esiti anche dopo il push su `main`.

La suite di tooling controlla la capsula con un registro sintetico, le migrazioni,
il client Data Bridge, l’installatore e la consegna PH con trasporti simulati.
La CLI privata del provider Telegram e il servizio reale restano esterni.
PH Explorer usa snapshot sintetici e una mappa offline in Chrome su GitHub.
L’[anteprima B](ANDROID_JOURNEYS.md#anteprima-b-separata-su-pixel) richiede
prove specifiche per variante e manifest prima di un’installazione autorizzata.
Non avviare i servizi personali per verificare il codice.
Se il controllo segnala percorsi sorvegliati modificati, confronta lo SHA
`freshness.reviewed_commit` con il commit candidato per i soli
`freshness.watch_paths`. Verifica che schema, comandi e regole della capsula
corrispondano al sorgente. Registra lo SHA appena revisionato in
`project-capsule.yaml` in un commit successivo e attendi Actions sullo SHA finale.

## App language

English is the only supported language in PersonalHub. Write all app-owned text in English, including screen copy, accessibility labels, widgets, notifications, validation messages, and bundled forms. Put new Android strings in the default resources and package English only. Keep stored records, stable keys, and import compatibility intact. Android system surfaces and content supplied by users or external services can use their original languages.

## Android testing, QA and devices

### Device choice and targeting

La decisione del 23 dicembre 2026 sostituisce la selezione del 10 dicembre.
Unit test, Robolectric, build, lint e strumenti girano sui runner GitHub.
L’instrumentation usa un emulatore Android 15 effimero con pacchetti QA isolati,
fixture sintetiche e accesso ADB limitato al runner. Usa il
[workflow dedicato](../.github/workflows/android-instrumentation-ci.yml).
Per uno scenario mancante estendi il workflow pertinente con un caso sicuro.
Nessun ripiego su un AVD Fedora, Codex Cloud o sul telefono personale.

Solo una richiesta di accettazione sul dispositivo reale o di installazione
finale attiva le procedure Pixel. Tieni firma, backup, dati, prove personali
e consegna fuori da Actions. Mantieni un solo proprietario del dispositivo.

- When Android device/UI QA or performance profiling is needed, use the installed `$test-android-apps` plugin where applicable: its `android-emulator-qa` and `android-performance` skills provide UI/logcat/screenshots and Perfetto/Simpleperf/gfxinfo evidence. It is optional when no such evidence is needed. The plugin does **not** own emulator startup, APK distribution, safety, or device selection; the current MegaVault/PersonalHub protocol takes precedence over generic plugin adb/Gradle recipes.
- The hosted instrumentation job owns emulator startup, targeting, teardown and reports. The tooling workflow checks the legacy controller using fixtures only. Do not start a local AVD to repeat hosted work.
- For explicitly requested physical shortcut acceptance on an already updated device, use `tools/android_shortcut_alias_smoke.py` with the verified serial, exact APK, `--already-installed` and a private evidence directory. Keep the SHA-256 match, runtime permissions and pre/post notifications. Never infer the package or target from an unrelated build.
- For any Gradle connected Android test acceptance gate, invoke the command through python3 tools/android_connected_test_gate.py -- .... The wrapper preserves nonzero child status and also fails closed on known instrumentation/cleanup false-success markers such as INSTRUMENTATION_FAILED and DELETE_FAILED_INTERNAL_ERROR; never accept BUILD SUCCESSFUL alone as device-test evidence. Gradle connected tests run only with exactly one online emulator and no other attached ADB target: ANDROID_SERIAL is not sufficient to isolate Gradle from a physical Pixel. With another device attached, use explicitly targeted `adb -s <facade-returned-emulator-serial> shell am instrument ...` through the same gate, never unscoped Gradle connected tests. Physical instrumentation through the gate additionally requires `--allow-physical-device` and the separate pre/post notification protocol.
### Run tests and preserve evidence

- Segui l’URL del run già in corso. Un timeout del client non giustifica una seconda compilazione. Se il runner fallisce, esamina la fase e il log pertinenti prima di un nuovo tentativo.
- Physical-device androidTests must keep their physical-device safety guards. Never weaken a Pixel/non-generic/non-SDK guard just to make the same test run on the canonical emulator. When acceptance requires emulator QA for behavior previously covered only by a physical-device test, add or use a narrowly scoped emulator-safe test instead; keep physical-only tests physical-only.
- Conserva lo storico dei test PH ricorrenti e delle misure prestazionali significative nel database dedicato `~/.local/share/personalhub-qa/test-history.sqlite3`, separato dai dati dell'app e da Git. Usa `tools/android_test_history.py` e, per instrumentation, `tools/android_connected_test_gate.py --history-context ... --history-log ...`; dettagli in `docs/ANDROID_TEST_HISTORY.md`. Per ogni profiling usa anche il manifesto e la migrazione descritti nella sezione “Profiling del Pixel” dello stesso documento. Registra anche fallimenti/esecuzioni incomplete, gli hash degli APK realmente provati e il contesto dispositivo/build; non inventare valori retroattivi e non equiparare tempi di avvio misurati a PASS funzionale.
- Il job `unit` registra i test JUnit tramite `tools/android_test_history.py run-junit` e rifiuta report assenti o invariati. Per la strumentazione il workflow seleziona la variante QA e verifica i pacchetti sull’emulatore. Gli archivi temporanei del runner non aggiornano lo storico privato del Pixel.
### Pixel access and APK installation

- When testing or installing on the physical Pixel would require the user to stop using it, first send and verify **both Fedora desktop and Telegram** notifications through the already configured notification channels, explicitly asking the user to stop using the Pixel. Do not begin that exclusive/disruptive interaction if either notification fails; avoid touching the phone until access is safe. After **all** such interaction has ended, send and verify both completion notifications saying the Pixel can be used again, including after a test failure or cancellation; if the device state remains uncertain, notify that explicitly rather than falsely saying it is free. No pre/post notifications are needed for emulator/TCL or genuinely non-disruptive Pixel checks. This narrow safety exception does not authorize ordinary Telegram progress/status messages or expose credentials.
- For a physical-Pixel APK install, use `python3 tools/android_pixel_apk.py install` after the required build. It resolves the exact debug artifact from Gradle `output-metadata.json`, resolves the physical Pixel through the existing preflight library, and always scopes `adb install -r` to that serial. Do not guess `app-debug.apk`, parse `adb devices` manually, or attempt an unscoped install first.
### Profiling and inspection tools

- For Pixel Perfetto queries, use `python3 tools/android_perfetto_query.py TRACE --query-file QUERY.sql` (or `--query` for short SQL) when the trace path is already known. When the task only needs to reuse the newest existing PersonalHub trace, use `python3 tools/android_perfetto_query.py --latest-trace --query '…'`; the helper searches the known runtime roots and already defaults to the canonical benchmark `trace_processor_shell_aarch64`. Do not probe the processor with `--help`, `rg --files`, `find`, `which`, or manual ADB first; fall back to manual discovery only if the helper reports a concrete blocker.
- Per ripetere l'analisi host dell'audit del 27 ottobre con i relativi input, esegui `tools/host_perfetto.py audit trace` oppure `tools/host_perfetto.py audit capture` dalla directory che contiene gli input. FEU gestisce il client Python e verifica il binario Linux indicato dal manifest della wheel. Il launcher usa il lock condiviso delle dipendenze.
- Anche le verifiche di FEU sono remote. Il workflow `dependency-graph.yml` risolve le configurazioni e le sole proposte pubbliche di vincoli Maven. `perfetto.yml` usa una traccia sintetica e le versioni pubbliche richieste. Ogni prova riguarda il commit e gli input indicati. Un tentativo su una proposta non vale come prova dei file già pubblicati. Il controllo di Explorer usa sempre fixture. Non caricare archivi, tracce o altri dati personali.
- For Android UI inspection during QA, use `python3 tools/android_ui_summary.py --serial <serial>` instead of printing raw `uiautomator` XML. When checking a known label/value/error, prefer `--match '<regex>'` so only relevant semantic nodes are emitted. Print the full XML only if the compact helper fails or cannot provide evidence required by the task; do not emit repeated full-tree dumps for routine navigation.
- Il job `host` di Android tooling and migrations esegue una sola volta `tools/test_android_emulator_stack.py`, comprese le regressioni e il controllo della cache Python. Per l’avvio effettivo dell’emulatore consulta il job `instrumentation`.

### Android Advanced Protection on the Pixel

On 2 December 2026, the physical Pixel 8a (Android 17, build
`CP4A.261105.040.A1`) accepted the signed PersonalHub v101 APK via
`adb install -r` over both USB and Wireless Debugging. The device reported
Advanced Protection enabled before and after each installation. The installed
APK SHA-256, app ID and original installation time matched the pre-test
values. PersonalHub opened in the foreground after both replacements. A
verified encrypted backup was available before testing.

The test reinstalled the same v101 APK in place. It covered package
replacement with device protection active, with a higher-version upgrade
and database migration outside the test scope. For future installs, follow
the physical Pixel procedure above and connect USB while the phone is
unlocked. Check device protection with
`adb -s <pixel-serial> shell cmd advanced_protection is-protection-enabled`
before and after the install.

## NV, packaging and release

- `NV.txt` supplies both Android `versionCode` and `versionName`. Increase it by exactly one for every new version integrated into `main`, including integrations without an APK. Read the current value on the remote `main` and include the next integer and a single LF in the candidate before verification. Multiple commits, test runs, fixes and builds of the same candidate share the number. If `main` advances, preserve the intervening changes, recalculate the number from the new base and verify the new candidate. Integrate the exact tested SHA. A later build or delivery of that same version keeps its number.
- Android tooling checks the proposed increment on task branches that change NV. It compares each push to `main` with the previous tip and requires exactly +1. A working branch with unchanged NV is unfinished. Prepare the increment before integration. Keep the existing package and delivery checks independent of this version check.
- Before installing a final APK on the Pixel or publishing/sending it via Telegram/GitHub, automatically verify its **actual packaged manifest** with `tools/verify_apk_version.py`: application ID must be `com.gernalix.personalhub`, and `versionCode` and `versionName` must both match `NV.txt` (as must any declared delivery version). This fail-closed gate runs in `tools/android_pixel_apk.py install` and `tools/deliver_personalhub_apk.py`; missing inspection tools or mismatches BLOCK final distribution.
- The Home title is always `PersonalHub`; render only the version number, small and discreet, at the bottom-right.
- The default final delivery artifact is the canonically signed debug APK named exactly `<version>.apk` (for example `3.apk`) unless the task explicitly requires a release artifact. Every final distributable PersonalHub APK MUST be minified before final QA. The canonical sequence is **build → minify → sign → test → install → publish**, and every final device test, Pixel install and delivery must use that exact same byte-identical minified+signed APK. QA/benchmark/test-only APKs are not final delivery artifacts and do not inherit this delivery requirement.
- Minification is a pre-QA build step, never a post-test transport workaround. Once final QA starts, do not rebuild, minify, shrink, zipalign, post-process, re-sign or otherwise mutate the APK. If the minifier changes the artifact, restart final QA on that minified artifact. If the canonical minification step cannot run or produces an invalid artifact, final delivery is BLOCKED rather than silently shipping an unminified APK.
- After final QA and Pixel installation, attach the same immutable APK as a Telegram document to the authorized Personal Hub channel. The owner pins the numeric destination in `~/.config/personalhub/telegram-channel-id` with mode 0600. Keep the ID and the delivery evidence private. Verify the configured channel and bot access before sending.
- Use `python3 tools/deliver_personalhub_apk.py /path/to/<version>.apk --version <version>` only for an authorized final delivery. Never attach a private APK to a public release or workflow.
- Before recording delivery, open the destination and verify that the posted document has the expected name and size after refreshing. Record the version, SHA-256 of the APK sent and the channel post link or message ID in the release evidence. If an upload outcome is unclear, check the channel for the same attachment before retrying. Keep the verified APK for any retry and report delivery as pending until confirmed.

## Data, schema and upgrade behavior

- Per le operazioni richieste dagli agenti, usa [Data Bridge](DATA_BRIDGE.md) con lettura, revisione, anteprima e verifica. Le scritture passano per gli adapter del modulo e alimentano la History locale. L’autorizzazione permanente abilita il client sul profilo attivo. L’operazione richiesta resta circoscritta al consenso corrente dell’utente.

- Per modifiche a struttura Room, FK, associazioni tra moduli, ID canonici/locali, riferimenti tipizzati, campi JSON con link o tabelle runtime, leggi `DATABASE_RELATIONS.md` e `DATABASE_RELATIONS.json`. Aggiorna il catalogo di relazioni contestualmente alla modifica; Room/schema JSON resta la fonte dei vincoli SQL reali, il manifesto documenta anche i link semantici non dichiarabili come FK. Il workflow Architecture esegue il controllo delle relazioni e i test mirati con fixture. Non caricare snapshot personali. Non aggiungere vincoli SQLite, modificare dati live o creare nuove migrazioni solo per rendere navigabili i backlink; i collegamenti JSON/legacy potrebbero non risolversi. Non richiedere questa verifica per modifiche senza effetti sul contratto relazionale.

- Backup encryption/bundle changes must preserve the explicit always-changeable switch decision and file-completeness limits in BACKUP_SIMPLIFICATION_PLAN_20261114.md and BACKUP_PROTECTION.md. A database bundle is not proof that external photo/document bytes or full restore are covered. The coordinated restore intentionally retains a committed marker and keeps the old-process gates closed until app startup validates and retires it; do not remove this restart barrier as stale cleanup.

- Per Substances, consulta [SUBSTANCES_STOCK_BEHAVIOR.md](SUBSTANCES_STOCK_BEHAVIOR.md) prima di modificare pulsanti, disponibilità, assunzioni, History o Undo: la registrazione con scorta insufficiente è una decisione funzionale esplicita dell'utente.
- Keep the single `personalhub.db`, atomic validated import/export, and crash rollback. Never reintroduce `MigrationActivity`, `:core:migration`, legacy feature databases, or migration-map code.
- Pre-import backups may be removed only when no valid import-pending marker references them. Successful verified imports and startup recovery must clean obsolete pre-import backups.
- Before the first FINAL distributable APK build/delivery (not before each ordinary code/test compile) for a change that adds or alters UI, perform one focused source/UI gate for newly exposed values: raw epoch milliseconds, database IDs/UUIDs, cursors, and backend-only encodings must never be user-visible unless the feature explicitly requires them.

- Database-backed boot/update receivers must honor DatabaseStartupGate before DAO/snapshot reads, even when Application already refused startup; broadcasts can still arrive with no Activity. Cached startup validation must check the actual file schema. In isolated destructive fixtures, stop the test process before removing its incompatible DB so teardown cannot race receiver work.
- An APK build/install is not a database migration. PersonalHub intentionally carries no historical Room migrations in the APK: before installing a schema-incompatible build on a data-bearing device, migrate the live database externally with the checked-in migration runner, preserve a rollback copy, and require its schema/integrity report to PASS. Never use uninstall, clear-data, destructive fallback, or a user_version-only edit as a substitute. All ordinary interactive database-backed Activities must enter through `DatabaseStartupGate` before feature initialization so a stale schema is blocked instead of crashing; dedicated database recovery/import Activities are the explicit exception so a compatible externally migrated database can still be restored.

- Per l’incremento di versione segui [NV, packaging and release](#nv-packaging-and-release). Al primo ingresso in foreground dopo l'aggiornamento, mostrare il prompt "App updated to vX" chiudibile con "OK"; registrare una sola volta l'aggiornamento nel motore semantico condiviso da Audit e History. Nessun evento fittizio per una prima installazione e nessun incremento NV per build QA su package isolati. Le prove esclusive sul Pixel richiedono sempre notifiche Telegram e Fedora pre/post verificate.

## Procedura per agenti

1. **Prepara.** Apri `AGENTS.md` e `project-capsule.yaml` nella radice; verifica con `git status --short --branch` e `git rev-parse HEAD` quale sorgente stai leggendo.
2. Isola modulo, entrypoint e schema Room rilevanti. Prepara fixture sintetiche e segui i [controlli della capsula](#controlli-della-capsula-di-progetto) su GitHub.
3. Registra per ogni workflow lo SHA esatto, l’URL, il tentativo e l’esito di ciascun job. Un controllo mancante, saltato o interrotto lascia la verifica incompleta. La lettura dello stato da Fedora non costituisce un test locale.
4. Per un’accettazione esplicitamente richiesta sul Pixel concorda la finestra, verifica il backup cifrato, osserva lo stato prima dell’input e conserva il riscontro privato. Riporta a parte installazione, consegna e punto di ripresa.

Riferimenti locali: [`docs/ARCHITECTURE.md`](ARCHITECTURE.md).
