package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions as Revisions
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotFieldRevisionsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    @Before fun setup() {
        DatabaseGate.resume()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        Revisions.track(db, "*")
        Revisions.track(db, "activeChainRun")
        Revisions.track(db, "timeFenceRules")
        db.execSQL("INSERT INTO snapshot(id,json,saved_at_ms) VALUES(1,?,1)", arrayOf("""{"activeChainRun":null,"timeFenceRules":[],"appUsageMs":0}"""))
    }

    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseGate.resume()
    }

    private fun token(field: String = "activeChainRun") = requireNotNull(Revisions.read(db, field))
    private fun write(json: String) = db.execSQL("UPDATE snapshot SET json=?,saved_at_ms=saved_at_ms+1 WHERE id=1", arrayOf(json))

    @Test fun fieldTokenSurvivesUnrelatedSnapshotWritesButRootTokenDoesNot() {
        val chain = token()
        val rules = token("timeFenceRules")
        val root = token("*")
        write("""{"activeChainRun":null,"timeFenceRules":[],"appUsageMs":9}""")
        assertEquals(chain, token())
        assertEquals(rules, token("timeFenceRules"))
        assertNotEquals(root, token("*"))
        db.execSQL("UPDATE snapshot SET saved_at_ms=99 WHERE id=1")
        assertEquals(chain, token())
    }

    @Test fun changingAFieldBackToItsOldValueDoesNotReviveItsOldOwnershipToken() {
        val before = token()
        write("""{"activeChainRun":{"chainId":1,"stepIndex":0,"currentSessionId":7},"timeFenceRules":[],"appUsageMs":0}""")
        val during = token()
        write("""{"activeChainRun":null,"timeFenceRules":[],"appUsageMs":0}""")
        assertEquals(before.epoch, token().epoch)
        assertEquals(before.revision + 1, during.revision)
        assertEquals(before.revision + 2, token().revision)
    }

    @Test fun rollbackRestoresSnapshotAndTokensTogether() {
        val before = token()
        db.beginTransaction()
        try {
            write("""{"activeChainRun":{"chainId":1},"timeFenceRules":[]}""")
            assertNotEquals(before, token())
        } finally { db.endTransaction() }
        assertEquals(before, token())
        assertEquals("null", db.query("SELECT json_type(json,'$.activeChainRun') FROM snapshot WHERE id=1").use { it.moveToFirst(); it.getString(0) })
    }

    @Test fun deletingAndRecreatingANullSnapshotFieldStillInvalidatesOldTokens() {
        val before = token()
        db.execSQL("DELETE FROM snapshot WHERE id=1")
        db.execSQL("INSERT INTO snapshot(id,json,saved_at_ms) VALUES(1,?,2)", arrayOf("""{"activeChainRun":null}"""))
        assertNotEquals(before, token())
    }

    @Test fun malformedJsonInvalidatesTrackedFieldsWithoutBlockingTheExistingRecoveryPath() {
        val before = token()
        write("not-json")
        assertNotEquals(before, token())
    }

    @Test fun reinstallPreservesValidTokensButRepairOfAMissingTrackerChangesTheirEpoch() {
        val before = token()
        Revisions.install(db)
        assertEquals(before, token())
        db.execSQL("DROP TRIGGER hub_snapshot_revision_UPDATE")
        write("""{"activeChainRun":{"chainId":1}}""")
        assertEquals(before, token()) // The missing tracker cannot prove what happened.
        Revisions.install(db)
        assertNotEquals(before.epoch, token().epoch)
    }

    @Test fun unknownFieldsAreNotImplicitlyRevisionZeroAndTrackingAddsNoDomainHistory() {
        assertNull(Revisions.read(db, "futureOwner"))
        val before = db.query("SELECT count(*) FROM ${LocalHistoryStore.TABLE}").use { it.moveToFirst(); it.getLong(0) }
        Revisions.track(db, "futureOwner")
        assertEquals(before, db.query("SELECT count(*) FROM ${LocalHistoryStore.TABLE}").use { it.moveToFirst(); it.getLong(0) })
        try { Revisions.track(db, "invalid.path"); fail("JSON path syntax must not become a tracked field") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun aRealExportSnapshotPreservesTheEpochAndCounterAndPassesImportValidation() {
        write("""{"activeChainRun":{"chainId":1},"timeFenceRules":[]}""")
        val expected = token()
        val exported = File(context.cacheDir, "snapshot-revisions-export.db")
        try {
            DatabaseVault.snapshot(context, exported)
            assertTrue(DatabaseVault.validate(context, exported) >= 0)
            SQLiteDatabase.openDatabase(exported.path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
                raw.rawQuery("SELECT epoch,revision FROM ${Revisions.TABLE} WHERE field='activeChainRun'", null).use {
                    assertTrue(it.moveToFirst()); assertEquals(expected.epoch, it.getString(0)); assertEquals(expected.revision, it.getLong(1))
                }
            }
        } finally { exported.delete() }
    }
}
