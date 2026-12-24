package com.gernalix.personalhub

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.SystemClock
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.luoghi.data.PlaceGeoMetadataEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.contracts.database.HubExternalIdentity
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.gitdata.GitEditEvent
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryCommitMeta
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.HistorySearchIndex
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.database.capsules.notificationhistory.NotificationHistoryEvent
import com.gernalix.personalhub.core.database.capsules.notificationhistory.NotificationHistoryJournal
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.supercontacts.app.data.local.ContactCustomFieldDefinitionEntity
import com.supercontacts.app.data.repository.ContactCustomFieldKind
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** One fresh, disposable QA profile per test. No external Git repository or signed data. */
@RunWith(AndroidJUnit4::class)
class RuntimePersistenceDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val owner get() = PersonalHubDatabase.get(context)
    private val sql get() = owner.openHelper.writableDatabase
    private val marker = "probe" + UUID.randomUUID().toString().replace("-", "")
    private val now = System.currentTimeMillis()

    @Before fun requireDisposableDatabase() {
        check(context.packageName == "com.gernalix.personalhub.qa")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(DatabaseStartupGate.status(context).ready)
    }

    private fun reopened(read: (SupportSQLiteDatabase) -> Unit) {
        val other = PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DATABASE_NAME)
        try { read(other.openHelper.writableDatabase) } finally { other.close() }
    }

    private fun SupportSQLiteDatabase.number(statement: String, vararg args: String): Long =
        query(statement, args).use { check(it.moveToFirst()); it.getLong(0) }

    private fun SupportSQLiteDatabase.kind(id: String): String =
        query("SELECT entity_kind FROM hub_entities WHERE canonical_id=?", arrayOf(id)).use {
            check(it.moveToFirst())
            it.getString(0)
        }

    @TableProbe(
        "hub_entities", "hub_entity_aliases",
        "hub_external_identities", "place_check_in_counts",
        "place_geo_metadata", "mutation_events",
        "hub_local_changes",
    )
    @Test fun placesAndSharedIdentitiesResolveAfterReopen() = runBlocking {
        val places = PlaceRepository(context)
        val place = places.savePlace(null, marker, null, 55.0, 12.0, 75.0, null, "QA")
        val identities = CanonicalIdentityCapsule(context)
        val canonical = identities.canonicalId("places", place)
        val kind = sql.kind(canonical)
        val external = HubExternalIdentity(canonicalId = canonical, entityKind = kind,
            system = "fixture", sourceScope = "isolated", externalId = marker,
            linkMethod = "manual", createdAt = now, updatedAt = now)
        assertEquals(external.id, identities.linkExternal(external))
        places.saveGeoMetadataIfUnchanged(PlaceGeoMetadataEntity(place, 55.0, 12.0,
            source = "fixture", rawJson = "{}", searchText = marker))
        places.recordManualCheckIn(place, timestamp = now, notes = marker)
        val tags = SharedTagEngine(owner)
        val source = requireNotNull(tags.create(HubTagNamespaces.PEOPLE, marker + "Source").tag)
        val target = requireNotNull(tags.create(HubTagNamespaces.PEOPLE, marker + "Target").tag)
        val tagKind = sql.kind(target.id)
        tags.merge(source.id, target.id)

        reopened { db ->
            assertEquals(1L, db.number("SELECT check_ins FROM place_check_in_counts WHERE place_id=?", place))
            assertEquals(1L, db.number("SELECT count(*) FROM place_geo_metadata WHERE place_uuid=? AND search_text=?", place, marker))
            assertEquals(1L, db.number("SELECT count(*) FROM hub_external_identities WHERE external_id=? AND canonical_id=?", marker, canonical))
            assertEquals(1L, db.number("SELECT count(*) FROM hub_entity_aliases WHERE alias_canonical_id=? AND canonical_id=?", source.id, target.id))
            assertEquals(kind, db.kind(canonical))
            assertTrue(db.number("SELECT count(*) FROM mutation_events WHERE module='places' AND after_json LIKE ?", "%$marker%") > 0)
            assertTrue(db.number("SELECT count(*) FROM hub_local_changes WHERE table_name='places' AND after_key=?", "t" + place.toByteArray().joinToString("") { "%02X".format(it) }) > 0)
        }
        assertEquals(canonical, identities.resolveExternal(kind, "fixture", "isolated", marker)?.canonicalId)
        assertEquals(target.id, identities.resolve(tagKind, source.id)?.canonicalId)
    }

    @TableProbe(
        "hub_git_applied_patches", "hub_git_edit_context",
        "hub_git_history_field_stats", "hub_git_history_index",
        "hub_snapshot_field_revisions",
    )
    @Test fun localHistoryAndRevisionsPersistAcrossReopen() {
        val revision = SnapshotFieldRevisions.track(sql, "sessions")
        val event = GitEditEvent(marker, now, "qa", "ui", "fixture", marker,
            "places", "INSERT", marker, "nickname", null, null)
        sql.beginTransaction()
        try {
            GitDataTracking.setEditContext(sql, author = "qa", source = "ui", groupId = marker)
            assertEquals(1L, sql.number("SELECT count(*) FROM hub_git_edit_context WHERE actor='qa' AND group_id=?", marker))
            GitDataTracking.markPatchApplied(sql, marker, "{}")
            GitHistoryStore.indexCommitted(sql, listOf(event),
                listOf(GitHistoryCommitMeta(marker, "fixture/$marker.json", "nickname")), "a".repeat(40))
            GitDataTracking.clearEditContext(sql)
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        reopened { db ->
            assertEquals(revision, SnapshotFieldRevisions.read(db, "sessions"))
            assertTrue(GitDataTracking.isPatchApplied(db, marker))
            assertEquals(0L, db.number("SELECT count(*) FROM hub_git_edit_context WHERE group_id=?", marker))
            assertEquals(marker, GitHistoryStore.find(db, marker)?.id)
            assertEquals(now, db.number("SELECT last_occurred_at FROM hub_git_history_field_stats WHERE row_key=? AND column_name='nickname'", marker))
        }
    }

    @TableProbe(
        "contact_custom_field_definitions", "notification_history",
    )
    @Test fun customFieldsAndNotificationJournalSurviveReopen() = runBlocking {
        val definition = ContactCustomFieldDefinitionEntity(marker, null, marker, ContactCustomFieldKind.GENERIC.name, 0, now, now)
        owner.contactsDao().insertCustomDefinition(definition)
        assertEquals(definition, owner.contactsDao().getCustomDefinition(marker))
        val edited = definition.copy(title = marker + " updated", updatedAt = now + 1)
        owner.contactsDao().updateCustomDefinition(edited)
        NotificationHistoryJournal.record(context, NotificationHistoryEvent(
            DatabaseProfiles.activeProfileId(context), marker, "POSTED", now, 1642, title = marker))
        val query = "SELECT count(*) FROM notification_history WHERE emission_id=? AND event='POSTED' AND title=?"
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (sql.number(query, marker, marker) == 0L && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        reopened { db ->
            assertEquals(1L, db.number(query, marker, marker))
            assertEquals(1L, db.number("SELECT count(*) FROM contact_custom_field_definitions WHERE id=? AND title=?", marker, edited.title))
        }
    }

    @TableProbe(
        "hub_history_archived_events", "hub_history_archived_objects",
    )
    @Test fun archivedPayloadsRoundTripInCompleteBackup() {
        // Seed the two opaque, already archived payloads. Exercise the actual
        // complete-backup writer, verified reader and profile validator.
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        val payload = """{"event_id":"$marker","format_version":1}""".toByteArray()
        val attachment = marker.toByteArray()
        val hash = digest(attachment)
        sql.execSQL("INSERT INTO hub_history_archived_events(event_id,payload,sha256) VALUES(?,?,?)",
            arrayOf<Any>(marker, payload, digest(payload)))
        sql.execSQL("INSERT INTO hub_history_archived_objects(sha256,payload) VALUES(?,?)",
            arrayOf<Any>(hash, attachment))
        val backup = DatabaseVault.prepareDatabaseBundle(context)
        val copy = File.createTempFile("probe-", ".db", context.cacheDir)
        try {
            DatabaseBackupBundle.open(context, backup, 256_000_000L, 200).use { bundle ->
                val member = "profiles/${bundle.metadata.activeProfileId}.db"
                bundle.members.getValue(member).copyTo(copy, overwrite = true)
            }
            DatabaseVault.validate(context, copy)
            SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT payload,sha256 FROM hub_history_archived_events WHERE event_id=?", arrayOf(marker)).use {
                    assertTrue(it.moveToFirst())
                    assertArrayEquals(payload, it.getBlob(0))
                    assertEquals(digest(payload), it.getString(1))
                }
                db.rawQuery("SELECT payload FROM hub_history_archived_objects WHERE sha256=?", arrayOf(hash)).use {
                    assertTrue(it.moveToFirst())
                    assertArrayEquals(attachment, it.getBlob(0))
                }
            }
        } finally {
            SQLiteDatabase.deleteDatabase(copy)
            backup.delete()
        }
    }

    @TableProbe(
        "hub_history_fts_contact_fields", "hub_history_fts_contact_fields_docsize",
        "hub_history_fts_contact_fields_segdir", "hub_history_fts_contact_fields_segments",
        "hub_history_fts_contact_fields_stat", "hub_history_fts_finance_line_items",
        "hub_history_fts_finance_line_items_docsize", "hub_history_fts_finance_line_items_segdir",
        "hub_history_fts_finance_line_items_segments", "hub_history_fts_finance_line_items_stat",
        "hub_history_fts_finance_products", "hub_history_fts_finance_products_docsize",
        "hub_history_fts_finance_products_segdir", "hub_history_fts_finance_products_segments",
        "hub_history_fts_finance_products_stat", "hub_history_fts_finance_titles",
        "hub_history_fts_finance_titles_docsize", "hub_history_fts_finance_titles_segdir",
        "hub_history_fts_finance_titles_segments", "hub_history_fts_finance_titles_stat",
        "hub_history_fts_finance_transactions", "hub_history_fts_finance_transactions_docsize",
        "hub_history_fts_finance_transactions_segdir", "hub_history_fts_finance_transactions_segments",
        "hub_history_fts_finance_transactions_stat", "hub_history_fts_hub_activity_log",
        "hub_history_fts_hub_activity_log_docsize", "hub_history_fts_hub_activity_log_segdir",
        "hub_history_fts_hub_activity_log_segments", "hub_history_fts_hub_activity_log_stat",
        "hub_history_fts_hub_git_applied_patches", "hub_history_fts_hub_git_applied_patches_docsize",
        "hub_history_fts_hub_git_applied_patches_segdir", "hub_history_fts_hub_git_applied_patches_segments",
        "hub_history_fts_hub_git_applied_patches_stat", "hub_history_fts_hub_git_history_index",
        "hub_history_fts_hub_git_history_index_docsize", "hub_history_fts_hub_git_history_index_segdir",
        "hub_history_fts_hub_git_history_index_segments", "hub_history_fts_hub_git_history_index_stat",
        "hub_history_fts_mutation_events", "hub_history_fts_mutation_events_docsize",
        "hub_history_fts_mutation_events_segdir", "hub_history_fts_mutation_events_segments",
        "hub_history_fts_mutation_events_stat", "hub_history_fts_places",
        "hub_history_fts_places_docsize", "hub_history_fts_places_segdir",
        "hub_history_fts_places_segments", "hub_history_fts_places_stat",
        "hub_history_fts_sessions", "hub_history_fts_sessions_docsize",
        "hub_history_fts_sessions_segdir", "hub_history_fts_sessions_segments",
        "hub_history_fts_sessions_stat", "hub_history_fts_since_when_counters",
        "hub_history_fts_since_when_counters_docsize", "hub_history_fts_since_when_counters_segdir",
        "hub_history_fts_since_when_counters_segments", "hub_history_fts_since_when_counters_stat",
        "hub_history_fts_substances", "hub_history_fts_substances_docsize",
        "hub_history_fts_substances_segdir", "hub_history_fts_substances_segments",
        "hub_history_fts_substances_stat",
    )
    @Test fun externalContentIndexesSurviveReopenAndTrackEdits() = runBlocking {
        val places = PlaceRepository(context)
        val id = places.savePlace(null, marker, null, 55.0, 12.0, 75.0, null, "QA")
        val index = HistorySearchIndex.indexFor("places")
        fun matches(db: SupportSQLiteDatabase, term: String) = db.number(
            "SELECT count(*) FROM $index JOIN places ON places.rowid=$index.docid WHERE $index MATCH ? AND places.uuid=?",
            term, id)
        assertEquals(1L, matches(sql, marker))
        val edited = marker + "edited"
        places.savePlace(id, edited, null, 55.0, 12.0, 75.0, null, "QA")
        reopened { db ->
            assertEquals(0L, matches(db, marker))
            assertEquals(1L, matches(db, edited))
            val tables = requireNotNull(RuntimePersistenceDeviceTest::class.java.getDeclaredMethod("externalContentIndexesSurviveReopenAndTrackEdits")
                .getAnnotation(TableProbe::class.java)).tables.toSet()
            val indexes = db.query("SELECT name FROM sqlite_master WHERE type='table' AND upper(sql) LIKE '%USING FTS4%'").use {
                buildSet { while (it.moveToNext()) add(it.getString(0)) }
            }
            val covered = mutableSetOf<String>()
            for (name in indexes.filter { it.startsWith("hub_history_fts_") }) {
                check(name in tables && name.matches(Regex("[a-z_]+")))
                // SQLite checks the index against the external content with all
                // of its shadow tables intact. Never write shadow rows directly.
                db.execSQL("INSERT INTO $name($name) VALUES('integrity-check')")
                for (suffix in listOf("", "_docsize", "_segdir", "_segments", "_stat")) {
                    val table = name + suffix
                    assertTrue(db.number("SELECT count(*) FROM $table") >= 0)
                    covered.add(table)
                }
            }
            assertEquals(tables, covered)
        }
    }
}
