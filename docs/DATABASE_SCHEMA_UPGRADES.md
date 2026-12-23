# External database schema upgrades

PersonalHub does not ship historical Room migrations inside the APK. A data-bearing device must be moved to the schema required by the APK before database-backed screens run.

Determine the target from the exact selected APK/source, not from an old
run receipt. The source at PersonalHub v109 declares [Room schema 30](../core/database/schemas/com.gernalix.personalhub.core.database.PersonalHubDatabase/30.json).
Record the source schema, target schema and exact APK hash. Read the one
applicable migration below plus the safety and rollback requirements.
Historical consent to discard a specific QA dataset is not authorization
to discard data now.

## Runtime gate

DatabaseStartupGate runs before the Home UI and before every module Activity initializes feature code. A mismatched SQLite user_version produces a blocking compatibility screen instead of allowing Room-backed code to crash.

DatabaseVault.ensureStartupReady remains the structural validator. The gate is not a migration engine.

On first launch, Room creates its tables before `onOpen` installs the generation
row and runtime triggers. A process stop between those steps used to leave the
expected version on disk with an incomplete database. When no live database or
sidecars exist, the vault now prepares and validates `personalhub-first-open.tmp`
in the database directory. It publishes the closed, self-contained file by atomic
rename. A retry discards only this private staging file and its sidecars. An
existing `personalhub.db` still has to pass normal validation, including when
its schema number already matches. Never delete it to retry initialization.

`DatabaseStartupGateTest` covers pre- and post-rename interruption and preservation
of unexpected files. `InitialDatabaseDeviceTest` checks an interrupted first open
and a subsequent write and reopen on native Android SQLite in the emulator.

## Resuming an interrupted publication

The 23→24, 24→25, 26→27, 28→29 and 29→30 tools use
[`migration_publication.py`](../tools/migration_publication.py). Keep the
source and its WAL unchanged. Use a private destination on a single filesystem
that supports hard links. Publication records the request and artifact hashes
before linking the backup, migrated database and any sidecars. The receipt is
linked last.

After an interruption, preserve the staging files and
`<output>.publication-pending.json`. Run the same tool with the same source,
arguments and paths. It checks provenance and hashes before completing a
pending publication or accepting an existing receipt. If a destination has
no matching proof, stop and preserve the files for inspection. The receipt
does not replace validation of the target schema or a rollback copy before
device import.

## Schema 20 to 23

This historical path ends at Room schema 23. It is not the current APK target. Schema 21 removes the Salute domain from schema 20. Schema 22 adds the two Since When tables, and schema 23 adds the two finance photo/owned-item tables; the retained tables are unchanged.

Use:

- tools/migrations/personalhub_20_21.sql
- tools/migrate_personalhub_v20_to_v21.py
- tools/test_migrate_personalhub_v20_to_v21.py

The runner refuses non-v20 or wrong Room-identity sources, uses SQLite backup so WAL/SHM state is included, never mutates the source, suspends copied runtime triggers, removes Salute data/schema, writes user_version 21 plus the schema-21 Room identity, validates the complete current Room table/foreign-key/index contract, runs quick_check and foreign_key_check, and verifies hashes for every non-Salute table not intentionally touched.

Example:

    python3 tools/migrate_personalhub_v20_to_v21.py personalhub-v20.db --output personalhub-v21.db

Replace the live device database only after the JSON validation report says PASS. Preserve the original database and sidecars until v60 has passed runtime smoke testing.

For a schema 21 or 22 source, run `python3 tools/migrate_personalhub_v21_to_v23.py SOURCE.db --output TARGET.db`. For schema 20, first run the 20-to-21 runner on a copy and then run the 21-to-23 runner on its output. The second runner validates the source Room identity and table shapes, makes a SQLite snapshot including WAL state, adds only the four required tables, and requires `quick_check`, `integrity_check`, `foreign_key_check`, and exact hashes and counts of all existing table rows to pass. A schema 23 source is also copied and validated without a schema change.

An APK build/install is not a database migration. Never substitute uninstall, clear-data, destructive Room fallback, or a user_version-only edit.

## Schema 23 to 24 — canonical identities (925612)

Use `tools/migrate_personalhub_v23_to_v24.py`. Its output is prepared and validated outside Android; the APK contains no historical Room migration. See [CANONICAL_IDENTITIES.md](CANONICAL_IDENTITIES.md) for the classification and B8_HANDOFF_193828.md for the deployment and rollback procedure. Schema 24 requires Room identity `f5ff5327fbc3067a659ded92d66db243`.

The schema-23 database and previous APK remain usable before cutover. The new APK refuses schema 23 through DatabaseStartupGate; the previous APK cannot open schema 24. Compatibility means an explicit paired APK/database cutover and retained schema-23 backup, not simultaneous writes by different Room versions.

### Reusable paired Pixel cutover gate

For a **future** device still at schema 23, `tools/android_paired_cutover_v24.py` combines the previously manual safe steps in one guarded command: verify the Pixel and final APK, verify *both* notification receipts, temporarily suspend the app and force-stop its process to freeze writes while retaining enabled widget providers, back up the installed APK plus SQLite DB/WAL/SHM, produce a coherent SQLite snapshot, migrate and validate v24, compare the frozen source checksums again, stage and verify the target, retain the original DB/sidecars for rollback, and install exactly the validated APK. On failure after replacement, it attempts paired rollback to the previous APK and database; ambiguous recovery keeps the app frozen. Multiple profiles or stale sources are refused. It never clears app data. It never disables the package: Android removes widget providers and launcher bindings when a package is disabled. Suspension masks widgets temporarily and preserves their bindings; the helper verifies user-0 suspension and the unchanged enabled state, refuses an existing foreign suspension, and only removes a suspension it owns. After unfreezing, open the app to release Android’s temporary force-stop widget mask.

Use only inside the already-authorized **exclusive** Pixel window, after the new APK passed isolated tests. The explicit `--execute --allow-production` switches are both required. Keep the private `--output-dir` outside Git. Do not log or commit its contents.

```bash
python3 tools/android_paired_cutover_v24.py \
  --serial <verified-pixel-serial> \
  --new-apk /private/path/final-tested.apk \
  --output-dir /private/new-cutover-directory \
  --pre-notification /private/verified-pre-notifications.json \
  --execute --allow-production
```

The helper returns `PAIR_INSTALLED_QA_PENDING`, **not** a release PASS. A live app/History/Timer smoke test, data/ID and Git-export readback, verified post-test Fedora+Telegram notifications, and the normal immutable-APK delivery gate are still required. If those checks fail after activation, preserve post-cutover edits and reconcile them before a manual paired rollback. Never run this v23→v24 helper on a device already at schema 24. Host-only safety tests: `PYTHONDONTWRITEBYTECODE=1 python3 tools/test_android_paired_cutover_v24.py`.

## Schema 24 to 25 — shared Since When / Countdown counters

Schema 25 adds only `since_when_counters.mode`, a non-null text column defaulting to `SINCE_WHEN`. Existing counter values, IDs, links and tag assignments are preserved. Countdown uses the same canonical `since_when/counter` identity and editor; its local tag namespace and History module are `countdown`. Mode cannot be changed by the editor after creation.

Prepare a separate output with `python3 tools/migrate_personalhub_v24_to_v25.py SOURCE.db TARGET.db`. The source and WAL are never modified. The tool creates a private rollback snapshot and validation JSON; it validates Room shape/identity, canonical identities, every original field value, integrity and foreign keys. It retires only the generated counter mutation/Git triggers invalidated by the new column; Room reinstalls them before any feature write. `--rollback TARGET.db RESTORED.db` restores a validated copy of the original snapshot without replacing the source.

The existing paired Pixel helper also supports `--schema-upgrade 24-to-25` with the same notification, exact-APK, freeze, backup, hash, single-profile and paired rollback guards documented above. Its default remains `23-to-24` for compatibility. A paired rollback explicitly permits the backed-up debug APK version to downgrade alongside its original database; normal installs retain the existing version check. No source or device is changed by the migration preparation command alone.

Host gates: `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tools -p test_migrate_personalhub_v24_to_v25.py`, plus the paired-cutover and Pixel installer safety suites when those helpers change. Device acceptance and immutable final-APK delivery remain separate requirements.

## Schema 26 to 27 — Soldi transactions, purchased rows and local Cards

`tools/migrate_personalhub_v26_to_v27.py SOURCE.db TARGET.db --discard-soldi-test-data`
prepares a separate coherent SQLite snapshot and rollback copy. The explicit flag is
required: the user authorized deletion of all Soldi test data. This runner empties
only `finance_*` tables, recreates the transaction without `productId`, and adds
`finance_line_items` and `finance_cards`. It preserves transaction autoincrement
continuity to avoid reusing tombstoned canonical identities.

It keeps all other module values, notifications and app settings. Only obsolete
finance edges on retained prescriptions are detached; only Soldi-owned context
memberships/tag assignments are removed. Shared tags, contexts and the other
members survive. Soldi bindings become deleted and canonical identities become
tombstones, retaining historical/Countdown provenance. It verifies hashes of all
unrelated data, full Room shape/identity, canonical-reference checks,
`integrity_check` and `foreign_key_check`. Generated transaction triggers are
retired and reinstalled by the current app. The source is never modified.

The paired Pixel helper accepts `--schema-upgrade 26-to-27 --discard-soldi-test-data`
with the same freeze, notification, backup, exact-APK and rollback gates described
above. A schema-incompatible install is blocked until that procedure can run;
no clear-data, uninstall, user_version-only edit or destructive Room fallback.

### Minified APK custody during the paired cutover

When the installed APK is not debuggable, the runner needs `--maintenance-apk`:
a canonically signed, debuggable **test-only** build with the exact installed
version and the same canonical Room schema (v81/schema 26 for this delivery).
The runner first preserves the actual installed APK, suspends/force-stops the
package, validates the bridge manifest and bundled schema, then installs the
bridge while frozen. Only then does it read a coherent DB/WAL snapshot. It does
not initialize a feature on an incompatible database.

For a minified final APK also provide `--recovery-apk`, a debuggable test-only
build of the same final version and target schema (v82/schema 27 here). If a
failure occurs after installing the minified APK, the matching-schema recovery
APK reopens `run-as` while the app stays frozen; the existing paired rollback
then preserves the failed dataset and restores the original DB and original
APK. A failure before the DB swap restores the original APK before unfreezing.
Unknown APK replacement or unverified restoration keeps the app frozen.

Both bridges keep their respective reference versions and Room identities;
they are never final deliverables and never advance NV. The final artifact is
still built, minified, signed and tested once, then installed and published byte
for byte. All physical operations retain both pre/post notification gates.

## Schema 28 — Cards without application encryption

Schema 28 replaces the card field `encryptedNumber` with `number`.
The database and exports are standard SQLite and include complete card numbers.
There is no card passphrase.

Use the existing copy-and-validation runner with `--target-version 28` and
`--discard-soldi-test-data`. It supports source schema 26 (the installed Pixel)
or schema 27 (previous emulator candidates). Source 26 resets the user-authorized Soldi test records while preserving other
modules. Source 27 preserves all records and renames the card column. If an
encrypted card number is present, recovery is required before conversion.
The paired cutover helper accepts `26-to-28` and `27-to-28`.

## Schema 29 — People: custom fields

Adds only the field-definition table and a nullable foreign key on existing
contact fields, with two supporting indices. No existing contact, field, value,
photo or history record is transformed or removed. A null owner makes the
definition universal; values continue to be individually owned by contacts.
Unfilled universal definitions do not materialize empty value rows.

Prepare a new copy with
`python3 tools/migrate_personalhub_v28_to_v29.py SOURCE.db TARGET.db`.
The runner takes a WAL-aware snapshot, validates Room 28/29, compares all
original rows (including the old contact-field projection), verifies integrity
and foreign keys, and creates a private rollback backup and hash receipt.
It never replaces the source. Roll back to a separate copy with
`python3 tools/migrate_personalhub_v28_to_v29.py --rollback TARGET.db RESTORED.db`.
Generated triggers for contact_fields are rebuilt on first open.

The guarded paired Pixel helper accepts `--schema-upgrade 28-to-29`; no Soldi
reset is needed. The existing exact-APK, backup, notification, single-profile,
freeze, rollback and device-QA requirements remain mandatory. A host migration
PASS does not authorize installation or replacement of production data.

## Schema 30 — Sesso encounters

Adds the empty Room table `sex_encounters`, preserving every existing table and
row. The new record uses a stable UUID; People and Luoghi use nullable native
foreign keys to their canonical keys, and Timer uses the stable session canonical
ID as a logical link to avoid losing the link when the Timer projection is rebuilt.

`python3 tools/migrate_personalhub_v29_to_v30.py SOURCE.db TARGET.db` creates
a separate WAL-aware snapshot, validates both schemas and all pre-existing
rows, and publishes a private rollback backup and validation receipt. The source
is never replaced. Use the same script with `--rollback TARGET.db RESTORED.db`
to restore to a separate copy. Do not install a schema-30 APK on a data-bearing
device without the guarded paired cutover (`--schema-upgrade 29-to-30`),
exact-APK verification and physical-device QA.
The schema migration alone is not device installation.
