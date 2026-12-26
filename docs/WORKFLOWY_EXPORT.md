# Automatic Workflowy export

Enable **Integrate Workflowy**, select a fixed first event date and start **Automatic PersonalHub export**. Export is optional and off by default for each profile. It sends personal information, including financial and sexual information, to the selected external account. The encrypted API credential stays on the device. PH remains authoritative for application data. Editing Workflowy never changes records in PH.

## What appears in Workflowy

- **People** includes all non-deleted contacts, grouped contact details and dated initiatives. An exact link to another saved contact opens that person's original. Standard links and custom Link fields work for both individual and universal definitions. A custom field must match its definition and belong to the current contact or be universal. Generic fields, private fields and self-links do not create relationships. Related contacts use links in place of nested mirrors when a chain could become recursive.
- **Places** includes intentionally saved, non-archived places and their visits. A saved address can open a map. PH pairs a check-in and check-out only when the session and place agree and the pair is unambiguous.
- **Timer** includes sessions and quick events. An actual end and duration appear in the title. An open session shows *In progress* and can have an expected end in the details.
- **Finance** includes transactions, signed amounts, currencies and item lines.
- **Sex** includes encounters, existing Workflowy links and the selected fields allowed by the projection. Media, attachments and excluded credentials stay out of this export.

People and saved Places have no creation-date cutoff. Dated entries start on the configured local date, inclusive. The initial default is 23 December 2026. A later change of day or device timezone leaves the saved date and zone intact.

Each record has one original. Linked names open matching originals by identity, even when two names are identical. A reverse mirror appears under the related person, place or session. These links do not depend on the editor creating a backlink. Use **Open in PersonalHub** to return to the same entry in the active profile on a supported device. PH offers the reverse link once a sync has completed. See [deep links](deep-links-v1.md).

Each existing calendar day has one **PersonalHub** timeline across modules, sorted by instant. An interval crossing midnight has a mirror on the start and end dates. Native date chips, precise times and day links live in the details. Titles use 24-hour time. PH first resolves the existing calendar-day index, stops on ambiguous days, and uses the native calendar if needed.

## Sync and recovery

The post-commit observer coalesces changes into the existing network-constrained WorkManager chain. A saved fingerprint skips unchanged snapshots. The device reads the affected branches and updates changed content, relationships and sibling order. It reads Workflowy priorities independently of response order. Interrupted operations, offline work and rate limits can require several attempts. Desktop is optional. Every operation checks the current profile, credential generation and opt-in.

The profile database stores a checksummed index in dedicated preference rows. It contains identities, relationships, change hashes and pending operations. The navigation cache is derived from completed syncs. No parallel database or separate access key is required. PH reads earlier V1 and V2 metadata in place. It keeps existing IDs, verifies the previous generated text, preserves user notes and children and uses a completed Archive for retired locations. A changed title or ambiguous match can stop reconciliation for review.

After a restore, select the correct profile and account. Re-enable the device credential if needed and choose **Check links and sync now**. Without a local index, PH uses the profile-specific home link, canonical return links and original IDs of mirrors. Keep these functional links intact. A title alone cannot identify a contact. Before retiring a V2 registry, keep a restorable backup, exclude concurrent writers, verify every original, mirror, manual addition and return link and repeat reconciliation. Do not run a legacy exporter against the migrated account.

During an in-place transfer, a completed V2 registry can retain its final page under the preceding page. This prevents earlier exporters from restoring the old layout. PH accepts this arrangement only when the home link identifies the registered root and every page matches the profile, manifest and checksums. PH leaves the registry in place. A missing page, an extra child at the transfer location or a mismatched profile stops recovery before any writes.

An initiative or visit transferred from V2 may have a profile-specific **Open in PersonalHub** link based on its existing export key. The app opens the matching active event and upgrades that link in place during reconciliation. Conflicting keys stop recovery. Opening an entry in Workflowy can also turn a bare domain into a link or change how a query separator is encoded. PH accepts the same destination and text while preserving edits that need review.

Settings show progress in processed entries, last success with count, latest failure and readable timestamps. Status is local to the device and profile. Unchanged snapshots, queued work and cancelled attempts do not advance the successful-sync time. Diagnostics exclude private content. Hosted tests use synthetic records exclusively. Real delivery and navigation require separate device and account verification.
