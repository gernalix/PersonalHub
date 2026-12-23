package com.example.multitimetracker.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import org.json.JSONObject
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
class SnapshotWriteFenceTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val sql get() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    @Before fun setup() {
        DatabaseGate.resume()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        saveUsage(10)
    }

    @After fun cleanup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        DatabaseGate.resume()
    }

    private fun saveUsage(usage: Long) = SnapshotStore.save(context, tasks = emptyList(), tags = emptyList(),
        closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = usage,
        activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())

    private fun externalWrite(usage: Long) {
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context))).put("appUsageMs", usage)
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
    }

    private fun assertStale(block: () -> Unit) {
        try { block(); fail("A superseded loaded snapshot must not be written") }
        catch (_: StaleSnapshotWrite) { }
    }

    @Test fun matchingLoadedVersionCommitsAndReturnsItsActualNewReceipt() {
        val loaded = SnapshotStore.loadForUpdate(context)
        assertEquals(10L, loaded.snapshot?.appUsageMs)
        val saved = SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) }
        assertEquals(20L, SnapshotStore.load(context)?.appUsageMs)
        assertEquals(SnapshotFieldRevisions.read(sql, "*"), saved.version.revision)
        assertNotEquals(loaded.version.revision, saved.version.revision)
    }

    @Test fun staleSourceIsRejectedBeforeRunningItsSaveCallback() {
        val loaded = SnapshotStore.loadForUpdate(context)
        externalWrite(99)
        var called = false
        val current = requireNotNull(SnapshotSqlite.readSnapshot(context))
        assertStale { SnapshotWriteFence.save(context, loaded.version) { called = true; saveUsage(20) } }
        assertFalse(called)
        assertEquals(current, SnapshotSqlite.readSnapshot(context))
    }

    @Test fun sameValueAfterAnInterveningChangeDoesNotApproveTheOldCache() {
        val loaded = SnapshotStore.loadForUpdate(context)
        externalWrite(99)
        externalWrite(10)
        assertEquals(loaded.snapshot?.appUsageMs, SnapshotStore.load(context)?.appUsageMs)
        assertStale { SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) } }
        assertEquals(10L, SnapshotStore.load(context)?.appUsageMs)
    }

    @Test fun sqlBoundaryRechecksEvenAfterTheOuterPrecheckPassed() {
        val loaded = SnapshotStore.loadForUpdate(context)
        assertStale {
            SnapshotWriteFence.save(context, loaded.version) {
                externalWrite(99) // Models a writer outside this scope, after its early check.
                saveUsage(20)
            }
        }
        assertEquals(99L, SnapshotStore.load(context)?.appUsageMs)
    }

    @Test fun receiptNeverAdoptsAnUnrelatedWriteAfterOurCommit() {
        val loaded = SnapshotStore.loadForUpdate(context)
        val saved = SnapshotWriteFence.save(context, loaded.version) {
            saveUsage(20)
            externalWrite(99)
        }
        assertNotEquals(SnapshotFieldRevisions.read(sql, "*"), saved.version.revision)
        assertStale { SnapshotWriteFence.save(context, saved.version) { saveUsage(30) } }
        assertEquals(99L, SnapshotStore.load(context)?.appUsageMs)
    }

    @Test fun failedSqlWriteRollsBackItsTokenAndReleasesTheScope() {
        val loaded = SnapshotStore.loadForUpdate(context)
        sql.execSQL("CREATE TRIGGER qa_snapshot_write_failure BEFORE UPDATE ON snapshot BEGIN SELECT RAISE(ABORT,'synthetic write failure'); END")
        try {
            try { SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) }; fail("SQL failure must propagate") }
            catch (error: Exception) {
                assertFalse(error is StaleSnapshotWrite)
                assertTrue(error.toString().contains("synthetic write failure"))
            }
            assertEquals(loaded.version.revision, SnapshotFieldRevisions.read(sql, "*"))
            assertEquals(10L, SnapshotStore.load(context)?.appUsageMs)
        } finally { sql.execSQL("DROP TRIGGER qa_snapshot_write_failure") }
        SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) }
        assertEquals(20L, SnapshotStore.load(context)?.appUsageMs)
    }

    @Test fun reopenedDatabaseDoesNotAcceptAnOldInstanceWithIdenticalCopiedTokens() {
        val loaded = SnapshotStore.loadForUpdate(context)
        PersonalHubDatabase.closeInstance()
        assertEquals(loaded.version.revision, SnapshotFieldRevisions.read(sql, "*"))
        assertStale { SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) } }
        assertEquals(10L, SnapshotStore.load(context)?.appUsageMs)
    }

    @Test fun anUncommittedOuterTransactionCannotProduceACommittedSaveReceipt() {
        val loaded = SnapshotStore.loadForUpdate(context)
        sql.beginTransaction()
        try {
            var called = false
            try {
                SnapshotWriteFence.save(context, loaded.version) { called = true; saveUsage(20) }
                fail("An inner commit cannot certify the outer transaction")
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("commit boundary"))
            }
            assertFalse(called)
        } finally { sql.endTransaction() }
        assertEquals(10L, SnapshotStore.load(context)?.appUsageMs)
        SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) }
        assertEquals(20L, SnapshotStore.load(context)?.appUsageMs)
    }

    @Test fun firstWriterGetsARealTokenAndStillReadsEligibleLegacyData() {
        val legacy = requireNotNull(SnapshotSqlite.readSnapshot(context))
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().putString("snapshot_json", legacy).commit()
        val loaded = SnapshotStore.loadForUpdate(context)
        assertEquals(10L, loaded.snapshot?.appUsageMs)
        assertEquals(loaded.version.revision, SnapshotFieldRevisions.read(sql, "*"))
        SnapshotWriteFence.save(context, loaded.version) { saveUsage(20) }
        assertEquals(20L, SnapshotStore.load(context)?.appUsageMs)
    }
}
