package com.gernalix.personalhub.core.database.capsules.gitdata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimerGitRevertBoundaryTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val sql get() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    @Before fun setup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        GitHistoryStore.install(sql)
    }
    @After fun cleanup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    // Deliberately no Git payload files: refusal must precede loading Git or creating a sandbox.
    private fun index(id: String, table: String, group: String = "mixed") {
        sql.execSQL("""INSERT INTO hub_git_history_index(
            id,occurred_at,author,source,group_id,table_name,operation,row_key,
            changed_columns,history_path,commit_sha)
            VALUES(?,10,'user','ui',?,?,'UPDATE','31','title','not-a-real-file','not-a-real-commit')""",
            arrayOf(id, group, table))
    }
    private fun assertUnchanged() {
        sql.query("SELECT count(*) FROM hub_git_history_index WHERE reverted_by IS NOT NULL").use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
        }
        sql.query("SELECT name FROM finance_accounts WHERE id='preserved'").use {
            assertTrue(it.moveToFirst()); assertEquals("Keep", it.getString(0))
        }
    }
    private fun preserve(id: String, table: String, group: String) {
        ArchivedHistoryStore.preserveEvent(sql, JSONObject().put("format_version", 1).put("event_id", id)
            .put("timestamp_ms", 10).put("group_id", group).put("table", table).put("operation", "update")
            .put("row_key", "31").put("before", JSONObject().put("title", "Before"))
            .put("after", JSONObject().put("title", "After")))
    }
    private fun preserveRow() {
        sql.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('preserved','Keep','EUR','0',1,1)")
    }

    @Test fun rawPreviewRejectsEverySessionStorageTableBeforePayloadAccess() {
        for (table in listOf("sessions", "session_tags", "snapshot")) {
            index(table, table, table)
            val preview = GitHistory.previewRevert(context, table)
            assertFalse(preview.safe)
            assertTrue(preview.blockingReason!!.contains("Timer-owned Undo"))
            assertEquals(listOf(table), preview.tables)
        }
    }

    @Test fun selectingAnOrdinaryMemberCannotBypassTheTimerGroupBoundary() {
        preserveRow()
        index("ordinary", "finance_accounts")
        index("timer", "sessions")
        val preview = GitHistory.previewRevert(context, "ordinary")
        assertFalse(preview.safe)
        assertEquals(2, preview.eventCount)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "ordinary") }
        assertUnchanged()
    }

    @Test fun bulkAuthorUndoRejectsTheEntireExpandedGroupWithoutPartialChanges() {
        preserveRow()
        index("ordinary", "finance_accounts")
        index("timer", "session_tags")
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "user", 0, 20) }
        assertUnchanged()
    }

    @Test fun intakeEventsCannotFallBackToArchivedOrPartialSqlUndo() {
        for ((action, images) in mapOf(
            "created" to (null to """{"quantity":1}"""),
            "updated" to ("""{"quantity":1}""" to """{"quantity":2}"""),
            "deleted" to ("""{"quantity":1}""" to null),
        )) {
            val transaction = "intake-$action"
            MutationEventStore.append(sql, MutationEventDraft(transactionId = transaction,
                module = "substances", eventType = "substances.intake.$action", entityType = "intake",
                entityId = "synthetic", actorSource = "ui", beforeJson = images.first, afterJson = images.second))
            // The archive can contain only the stock side of the owner's operation.
            index("git-$action", "substances", transaction)
            preserve("git-$action", "substances", transaction)
            assertNull(action, MutationUndoResolver.resolve(sql, transaction))
            val preview = GitHistory.previewRevert(context, "git-$action")
            assertFalse(preview.safe)
            assertTrue(preview.blockingReason!!.contains("intake-owned Undo"))
            assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "git-$action") }
        }
    }

    @Test fun mixedArchivedIntakeGroupRefusesPreviewAndRevertBeforeAnyWrite() {
        preserveRow()
        index("ordinary", "finance_accounts")
        index("intake", "intake_events")
        val preview = GitHistory.previewRevert(context, "ordinary")
        assertFalse(preview.safe)
        assertTrue(preview.blockingReason!!.contains("intake-owned Undo"))
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "ordinary") }
        sql.execSQL("UPDATE hub_git_history_index SET reverted_by='previous' WHERE id='intake'")
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "user", 0, 20) }
        sql.execSQL("UPDATE hub_git_history_index SET reverted_by=NULL WHERE id='intake'")
        assertUnchanged()
    }

    @Test fun semanticTimerAndMixedGroupsDoNotFallBackToGitButOrdinaryGroupsStillCan() {
        for (module in listOf("timer", "people")) {
            val transaction = "semantic-$module"
            MutationEventStore.append(sql, MutationEventDraft(transactionId = transaction,
                module = module, eventType = "$module.session.updated", entityType = "session",
                entityId = "synthetic", actorSource = "ui",
                beforeJson = """{"title":"Before"}""", afterJson = """{"title":"After"}"""))
            index("git-$module", "contacts", transaction)
            preserve("git-$module", "contacts", transaction)
            if (module == "timer") assertNull(MutationUndoResolver.resolve(sql, transaction))
            else assertNotNull(MutationUndoResolver.resolve(sql, transaction))
        }
        val transaction = "mixed-semantic"
        MutationEventStore.append(sql, MutationEventDraft(transactionId = transaction,
            module = "people", eventType = "people.person.updated", entityType = "person", entityId = "synthetic",
            beforeJson = """{"title":"Before"}""", afterJson = """{"title":"After"}"""))
        index("mixed-ordinary", "contacts", transaction)
        index("mixed-timer", "sessions", transaction)
        preserve("mixed-ordinary", "contacts", transaction)
        preserve("mixed-timer", "sessions", transaction)
        assertNull(MutationUndoResolver.resolve(sql, transaction))
    }
}
