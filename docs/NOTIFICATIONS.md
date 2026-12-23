# Notifications archive

This page covers notifications **observed by Android’s listener**. For scheduling
or publishing PersonalHub reminders, see [Alerts](ALERTS.md#scheduling-and-recovery).
A collector callback, a submitted notification and a notification the user saw
are different evidence. Do not copy captured content into Git or the profile DB.

Notifications is a feature capsule with its own private `noBackupFilesDir/notifications.sqlite`.
This intentional exception to the main database ownership rule is required by the notification goal:
notification contents never enter PersonalHub Git Data, Datasette, sync journal or the main DB.
Complete SAF backups include the archive as `archives/notifications.sqlite` inside the
versioned bundle; the complete-backup owner applies the explicit encryption setting.
Legacy individual archive import remains available in Database and backup.
Raw events are append-only, enforced by SQLite triggers; active keys are disposable state.
Search is FTS4 with bound quoted tokens; app/date and key lookups are indexed. Queries are bounded.
UTC instants are persisted, local dates are converted at device midnight including DST.

The Android-owned NotificationListenerService has no polling or wakelock. Its default, user-disableable continuity mode promotes this same listener to a silent `specialUse` foreground service; it does not create a second collector.
Callbacks detach serializable text/MessagingStyle snapshots to a bounded ordered asynchronous writer.
Storage/queue/capture failures set a visible non-content error indicator. Callback payloads are never logged.
Unpersisted callbacks can be lost on process death; neither Android nor this module guarantees complete history.
Reconnect snapshots are OBSERVED, not invented POSTED/REMOVED history. Notification removal does not imply message deletion.
MessagingStyle sender/key/URI, timestamps, historic messages and attachment metadata are preserved; attachment content is never fetched.
No app-specific parsing or accessibility/web scraping is used. Sensitive content, other profiles and notification gaps can be hidden by Android.

The user must enable Notification access in Android settings. Revocation stops collection, leaving existing history readable.
Screenshots are allowed in the archive, conversation details and shared History.
Export uses a coherent validated VACUUM INTO snapshot under private storage,
then writes only to Android local external-storage/downloads document providers. Cloud providers are rejected.
Export is explicit; unencrypted local backups contain private contents and must be protected by the user.
The notification capsule does not upload directly to a cloud service. Archive restore and
complete bundle restore are described below and in BACKUP_PROTECTION.md. The archive
is device-wide and independent of main DB profiles.

Synthetic acceptance: ArchiveStoreTest checks posted/updated/removed classification, immutable old snapshots,
reconnection semantics, persisted reopen, structured/missing fields, FTS/app/date/DST boundaries and coherent export.

## Recurring text

The archive recognizes recurring phrases and distinctive single words in titles
and body text, including expanded text. Prefer the longest non-overlapping
expression of up to four words and 32 characters. Single words need four letters.
Common-word lists cover English, Italian and Danish. Skip handles, URLs, numeric
codes and technical tokens. A phrase is a text search across apps. Only an
explicit identity or conversation mapping can associate a contact with a record.

Require two distinct publications. Group updates and observations within the
same notification lifetime, ignore removal callbacks and summary notifications,
and allow a repost after removal to count again. Query the existing FTS4 index
with bound parameters and verify the whole expression in each visible field.
Read in small batches, cache only the screen's recent lookups in memory and
refresh on archive changes. The result list uses the original event IDs with no
inherited app, month or text filter. The original snapshots remain unchanged.

### Expanded preview B

Archive details expose the recorded Android category, profile, event type,
removal reason, conversation type and attachment format where available.
A missing group flag stays unknown. Only metadata is needed for an attachment
format lookup. Conversation results preserve the original sender mapping.

For a PH reminder, resolve a missing title, body, channel or scheduled time
from the matching attempt using the module and emission ID. Several callbacks
from the same emission count once. Preserve the original recipient type.
A shared calendar result for an external notification shows only the app and
time and opens the original event in Notifications.

## Database decision after 2026-10-09 steer
The original separation decision excluded notification/message contents from the then-existing
main-database Git export paths. Datasette synchronization had already been retired; it is not a
current consumer of the table inventory. Git Data transport is also retired in the current source.
Do not restore retired Android integrations to perform a separate external-service access check.

Keep the separate notification archive and profile-scoped People mapping: removal of a transport
does not authorize moving private messages into the main database or merging people by name.
Current automatic backup uses CompleteBackupExport and includes the archive through its backup
owner. Backup encryption follows the explicit user switch; the external folder can contain
unencrypted complete backups when that switch is off. See BACKUP_PROTECTION.md for coverage,
consistency, exclusions and the separate live-device acceptance still required.

## Unified Conversations
Archive schema v2 adds conversations, identities, messages, message_sources, people_mappings
and a transactional last-event cursor. The v1 upgrade adds only derived tables; raw events
and their immutability triggers are retained. Capture commits raw data before normalization,
so a normalization failure cannot discard a captured notification. Processing is ordered in
batches of at most 100 and resumes from the cursor, not from the start of history.

Structured MessagingStyle is preferred. Self/null senders and aggregate summaries are not
normalized as received messages. Text fallback requires a message category, a stable thread,
a nonempty title/text and a single line; it remains LOW confidence with unknown sender.
Timestamp-less contents use capture time, explicitly labeled. Attachment bytes are not read.

Deduplication scopes sender/text/timestamp/attachment tuples to their original app/user/thread
and preserves multiplicity in each observed snapshot. Every repeat retains event/slot/historic
provenance. Identical texts with distinct observed timestamps or same-snapshot multiplicity
remain distinct. Without platform message IDs, indistinguishable repeats cannot be proven
as separate messages: their multiple observations remain raw/source-linked and uncertainty
is shown. No absence from a newer snapshot asserts deletion. A same-sender/time content
variation is only a possible revision or distinct message, and both contents are preserved.

Shortcut/conversation IDs are scoped to app and Android user. Weak notification-key threads
are marked uncertain and split after an observed removal or reconnection gap. Name-only
senders are separate uncertain identities, not globally merged by name.

People associations use profile ID and stable public contact ID, validated through existing
read-only DAO contracts. Multiple conversations/apps and identities may link to one person;
multiple people may link to one thread. Links can be removed/replaced without altering raw
events or original threads. Missing/deleted People records are shown unavailable and can be
unlinked. No association is written to the Git-versioned main DB.

UI provides per-app thread lists, original-thread messages, person aggregate timelines,
text/app/person/local-period filters, sender/thread link editors and original notification
snapshots. Keyset pagination bounds timeline/thread queries to 100 rows, with indexed app,
time, signature, sender and mapping lookups. Provenance detail shows the latest 100 source
snapshots; every older source event remains in the raw searchable timeline.

Validation uses synthetic Robolectric/native SQLite only. No emulator was started, no Pixel
UI was controlled, no private device data was read, and no final distributable APK was built.
The test-android-apps device/performance workflows are not applicable to these host tests.
No resource measurements or device E2E result is claimed. Enable Notification access manually
after installing an integrated build; Android may omit/redact contents or disconnect collection.

## Collector continuity (Notisave comparison, 2026-11-14)

Aggiornamento backup della scelta (stessa data): `continuity_enabled` è ora
conservato dall'owner globale dell'archivio in `collector_settings`, non dalle
preferenze del profilo né dai metadati locali di connessione. Vedere il contratto
e le prove in BACKUP_PROTECTION.md, sezione «Continuità
Notifications: scelta globale recuperabile». Il solo booleano legacy viene
acquisito una volta; connected/errori/grant restano sul telefono. I nuovi backup
ripristinano la propria scelta; quelli storici che non la contengono conservano
la scelta canonica attuale. La scelta true richiede comunque Notification Access.
La nuova tabella è additiva, user_version resta2; le affermazioni storiche sotto
sullo schema invariato descrivono il rilascio v84, non questa estensione successiva.

Read-only inspection of the installed Notisave 274.1.3.2 (316), target SDK 35,
confirmed its own notification listener is a `specialUse` foreground service,
with a silent ongoing notification, `START_STICKY`, and a boot receiver.
Its bootstrap also toggles its own listener component before starting the service.
Neither Notisave nor PersonalHub was in the Pixel's battery optimization allowlist.
Only sanitized architectural observations are recorded here; proprietary APK,
disassembly and device/private archives remain outside Git.

PersonalHub implements the same foreground/sticky/boot recovery pattern on its
existing collector, using Android's explicit `requestRebind` rather than routine
component disable/enable. The Notifications screen starts/retries the mode from
a visible Activity and exposes a persistent user preference to turn it off.
Off removes foreground/started state while Android's ordinary authorized listener
binding continues. It never revokes access or deletes history. Boot and package
replacement restore the mode only when enabled and Notification Access is granted.
Boot recovery runs after unlock: no credential-protected archive is accessed at
locked boot. Revoking access stops foreground mode; permission is never silently
granted. Foreground-start denial is visible and leaves ordinary capture available.
The status shows connection/capture failures, includes no captured content, and
is excluded from its own archive to avoid status feedback events.

The foreground service shares PH's process, as Notisave's listener shares its app
process. It does not hold a wakelock, poll, schedule exact alarms or add battery
exemptions. Sticky restart is a recovery request, not a completeness guarantee:
force-stop, permission revocation and platform gaps remain outside it. Existing
raw events, derived messages and backup format/schema are unchanged.

## Bounded icons and avatars (2026-11-14)
The collector also detaches notification visuals into bounded thumbnails: application icon,
large notification icon and the most recent MessagingStyle sender icons, including historic
messages. The small notification icon is a fallback when there is no large icon. Up to four
visuals are retained per observed post/update/reconnect snapshot. No visual is fabricated for
a removal callback, and older text-only events are not retrospectively decorated with current
avatars. A notification's large icon can identify a group or conversation rather than a person.

Only icons delivered as Android bitmap/adaptive-bitmap/resource icons are rendered. URI and
raw-data icon types are skipped; there is no content-provider, file or network fetch. Each
thumbnail is at most 96 px on its longest side and 32 KiB as PNG, with further downscaling for
high-entropy images. At most 32 detached batches wait for the ordered writer, independent of
the existing text queue. Compression/hashing/SQLite work happens on the existing IO writer.
Application icons reuse one cached raster and encoded hash per app/profile (32-entry bounded
cache), invalidated by package add/change/replace/removal broadcasts. An unchanged app icon
is not reloaded, rerendered, recompressed or rehashed for every notification. A process restart
or cache eviction loads it again once; equal bytes still reuse the existing database BLOB.
No polling, second service, worker or wakelock is added.

SHA-256 of the encoded bytes deduplicates images across roles, apps and events. Private
`visual_assets` BLOBs and immutable raw-event hash references commit in the same transaction.
The additive table keeps archive user_version=2, preserves old events and remains outside
the main database, Git Data and Datasette. Distinct image payloads have both a 32 MiB total
cap and a 4,096-row cap. These caps cover image payloads, not the entire SQLite archive:
raw events, references, indexes and SQLite overhead still occupy space. At a cap, existing
images remain readable and reusable; new unique images are omitted and text collection
continues with a visible image-limit status. A bad optional bitmap also does not drop text.

The existing notifications.sqlite manual export and SAF autoexport include every image BLOB
and reference in the same coherent snapshot. Image inserts advance the existing backup
revision. Restore checks limits, byte lengths, hashes, decoded dimensions and reference
existence before replacing the live archive; its recovery copy retains the replaced archive.
Old schema-v2 text-only backups are accepted through additive staging. No companion image
folder or separate export schedule is needed. Archive rows/details and conversation-source
details load bounded thumbnails on IO; backend hashes are hidden from the detail display.

Additional local comparison of the installed Notisave 274.1.3.2 processing path confirmed
large-icon capture with small-icon fallback and SHA-256 icon deduplication. It also captures
notification pictures and color. PH's new support covers bounded icons and avatars; full
picture/attachment archiving is not part of this change. No new assertion about sender-side
message deletion follows from an icon or callback. Native-graphics/native-SQLite host tests
cover deduplication, optional-image failure, image size/count/byte limits, historical sender
icons, small-icon fallback, coherent backup/restore, legacy backups, corrupt bytes and missing
references. Live comparison and final APK acceptance remain separate device gates.


### Coordinated backup restore seam (2026-11-14)
NotificationsArchiveBackup now implements the core AuxiliaryDatabaseRestore owner
contract: preflight on a disposable copy, existing validated replacement, and a
reentrant exclusive archive-owner lock spanning multiple coordinator calls. Preflight
retains the source and live archive/revision, including additive visual compatibility;
it verifies actual image bytes as restore does. The coordinator-only replacement
does not schedule an export before the other databases commit. Existing URI restore
and export entrypoints retain their behavior. Full durable cross-database recovery
is still pending; see BACKUP_PROTECTION.md for lock order,
contract and receipts1700/1701/1698. No Pixel action or new release in this increment.

### Durable owner replacement for bundle recovery
The archive owner now forces its parent directory after atomic replacement, before
the bundle coordinator can persist a committed cross-database state. Its existing
pre-restore image is retained. Native isolated-library receipt1712 verifies actual
Android replacement/preflight and retained prior events; this is not whole-app
coordinator/process-restart acceptance. See BACKUP_PROTECTION.md for receipts,
lock ordering, pending/committed restart semantics and remaining user restore gates.

### Combined Android bundle restore acceptance
The real notification owner now participates in native whole-bundle/cold-process
proof with two Room profiles, a normalized message, People mapping, PNG icon and
portable acquired files. Commit1717/cold1718 pass; pending1719 was deliberately
force-stopped and remains recorded as interrupted/FAIL, followed by successful
automatic rollback/rebackup in cold1720. This is standalone instrumentation with
test-only startup Application, not final PH/Pixel rollout. Full contract, immutable
test APK hash and fixture/cleanup limits are in BACKUP_PROTECTION.md.


## Standalone restore applies recovered continuity (2026-11-15)

After a validated standalone `NotificationsArchiveBackup.restore`, the notification owner
applies its recovered continuity choice to the existing collector. Enabled requests the
foreground mode only with current Android Notification access; disabled sends a command
to remove foreground mode while retaining Android's listener binding. Restore cannot
transfer/grant Notification access. A rejected archive sends no runtime command. A runtime
command denied by Android records the existing visible continuity error; it does not turn
an already committed archive import into a reported data failure. Returning to the screen
also applies the persisted choice, and the checkbox refreshes after archive replacement.

The coordinated `restoreSnapshot` contract intentionally does NOT start a runtime while
other owners are being replaced: the bundle coordinator requires process restart first.
No second collector, timer or scheduler was added. Host1837 PASS11 covers continuity,
including five new standalone-restore cases;1838 PASS7 covers settings/legacy compatibility;
1839 PASS4 covers preflight/locking (wrapper1840). Total22 distinct fresh cases, zero skips.
Compile app and architecture PASS. Robolectric service commands and lifecycle are tested;
this is not new physical-Pixel or final APK acceptance.
