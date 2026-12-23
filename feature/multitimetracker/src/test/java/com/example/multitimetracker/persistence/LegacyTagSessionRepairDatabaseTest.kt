package com.example.multitimetracker.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.core.contracts.TaggedSessionRecord
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LegacyTagSessionRepairDatabaseTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val sql get() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    @Before fun setup() {
        DatabaseGate.resume()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        saveProjection(emptyList())
    }

    @After fun cleanup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        DatabaseGate.resume()
    }

    private fun record(id: Long) = TaggedSessionRecord(
        tagId = 7, tagName = "Synthetic tag", sessionId = id,
        sessionTitle = "Synthetic timer", startTs = 100, endTs = 200)

    private fun saveProjection(records: List<TaggedSessionRecord>) = SnapshotStore.save(
        context, tasks = emptyList(), tags = listOf(Tag(7, "Synthetic tag",
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
        closedSessions = emptyList(), tagSessions = records, installAtMs = 1, appUsageMs = 0,
        activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())

    private fun count(table: String): Long = sql.query("SELECT count(*) FROM $table").use {
        check(it.moveToFirst()); it.getLong(0)
    }

    @Test fun runningTagUsageSliceCannotCreateAClosedDuplicate() {
        val repository = SessionRepository(context)
        val id = repository.insertSession("Synthetic timer", 100, null, setOf(7))
        saveProjection(listOf(record(id)))
        val result = LegacyTagSessionRepair.repairIfNeeded(context)
        assertNull(result.error)
        assertFalse(result.changed)
        assertEquals(1, result.ambiguousOrMissingSession)
        assertEquals(1L, count("sessions"))
        assertEquals(1L, count("session_tags"))
        assertNull(repository.readSessionById(id)?.endMs)
    }

    @Test fun staleTagProjectionCannotResurrectADeletedSession() {
        val repository = SessionRepository(context)
        val id = repository.insertSession("Synthetic timer", 100, 200, setOf(7))
        saveProjection(listOf(record(id)))
        assertTrue(repository.softDeleteSession(id))
        val result = LegacyTagSessionRepair.repairIfNeeded(context)
        assertNull(result.error)
        assertFalse(result.changed)
        assertEquals(1L, count("sessions"))
        assertEquals(0L, sql.query("SELECT count(*) FROM sessions WHERE deleted_at_ms IS NULL").use {
            check(it.moveToFirst()); it.getLong(0)
        })
    }

    @Test fun genuinelyMissingLegacyClosedSessionIsStillRepairedOnce() {
        saveProjection(listOf(record(42)))
        val repaired = LegacyTagSessionRepair.repairIfNeeded(context)
        assertNull(repaired.error)
        assertEquals(1, repaired.createdSessions)
        assertEquals(1, repaired.inserted)
        assertEquals(1L, count("sessions"))
        assertEquals(1L, count("session_tags"))
        val repeated = LegacyTagSessionRepair.repairIfNeeded(context)
        assertNull(repeated.error)
        assertFalse(repeated.changed)
        assertEquals(1, repeated.alreadyPresent)
        assertEquals(1L, count("sessions"))
    }
}
