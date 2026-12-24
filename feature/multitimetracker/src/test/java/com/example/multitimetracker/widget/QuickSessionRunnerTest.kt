package com.example.multitimetracker.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.persistence.SessionRepository
import com.example.multitimetracker.persistence.SnapshotSqlite
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QuickSessionRunnerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val repository get() = SessionRepository(context)
    private val widgetId = 123

    @Before
    fun registerWidgetForActiveProfile() {
        clearFixtureDatabase()
        context.getSharedPreferences("quick_task_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        QuickSessionWidgetPrefs.register(context, widgetId)
    }

    @After
    fun clearFixtureDatabase() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test
    fun failedSaveRollsBackTheSessionAndNewTagWithoutFeedback() {
        var audits = 0
        var broadcasts = 0
        val snapshotBefore = SnapshotSqlite.readSnapshot(context)

        val result = QuickSessionRunner.run(
            context = context,
            appWidgetId = widgetId,
            sessionStarter = { title, at, tags ->
                repository.insertSession(title, at, endMs = null, tagIds = tags)
                error("forced failure after inserting session")
            },
            auditInsert = { _, _, _ -> audits += 1 },
            notifyChanged = { broadcasts += 1 },
        )

        assertEquals("forced failure after inserting session", (result as QuickSessionRunner.Result.Failure).error.message)
        assertTrue(repository.readRunningSessions().isEmpty())
        assertEquals(snapshotBefore, SnapshotSqlite.readSnapshot(context))
        assertEquals(0, audits)
        assertEquals(0, broadcasts)
    }

    @Test
    fun positiveIdWithoutASessionDoesNotEmitSuccessFeedback() {
        var feedback = 0
        val snapshotBefore = SnapshotSqlite.readSnapshot(context)
        val result = QuickSessionRunner.run(context, widgetId,
            sessionStarter = { _, _, _ -> 999L },
            auditInsert = { _, _, _ -> feedback++ },
            notifyChanged = { feedback++ },
        )
        assertTrue(result is QuickSessionRunner.Result.Failure)
        assertTrue(repository.readRunningSessions().isEmpty())
        assertEquals(snapshotBefore, SnapshotSqlite.readSnapshot(context))
        assertEquals(0, feedback)
    }

    @Test
    fun normalPathCreatesOneSessionAuditAndBroadcastFromAnEmptySnapshot() {
        var audits = 0
        var broadcasts = 0
        val result = QuickSessionRunner.run(
            context = context,
            appWidgetId = widgetId,
            auditInsert = { _, _, _ -> audits += 1 },
            notifyChanged = { broadcasts += 1 },
        ) as QuickSessionRunner.Result.Success

        val newTag = checkNotNull(SnapshotStore.load(context)).tags.single()
        assertEquals(0, JSONObject(checkNotNull(SnapshotSqlite.readSnapshot(context))).getJSONArray("chains").length())
        val session = repository.readRunningSessions().single()
        assertEquals("#temp", newTag.name)
        assertEquals(setOf(newTag.id), session.tagIds)
        assertEquals(result.sessionId, session.id)
        assertEquals(result.title, session.title)
        assertEquals(1, audits)
        assertEquals(1, broadcasts)
    }

    @Test
    fun widgetUsesAnIndependentSessionIdWhenTheStartTimeMatches() {
        val at = 10_000L
        val existingId = repository.insertSession("Existing", at, endMs = null, tagIds = emptySet())

        val result = QuickSessionRunner.run(context, widgetId, nowMs = at) as QuickSessionRunner.Result.Success

        assertNotEquals(existingId, result.sessionId)
        assertEquals(2, repository.readRunningSessions().size)
        assertEquals("Existing", repository.readSessionById(existingId)?.title)
        assertEquals(emptySet<Long>(), repository.readSessionById(existingId)?.tagIds)
        assertEquals(at, repository.readSessionById(result.sessionId)?.startMs)
    }

    @Test
    fun acceptsAnOlderSnapshotWithNullTags() {
        val legacySnapshot = JSONObject().put("installAtMs", 12L).put("tags", JSONObject.NULL)
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT INTO snapshot(id,json,saved_at_ms) VALUES(1,?,12)", arrayOf(legacySnapshot.toString()),
        )

        val result = QuickSessionRunner.run(context, widgetId) as QuickSessionRunner.Result.Success

        val snapshot = checkNotNull(SnapshotStore.load(context))
        assertEquals(12L, snapshot.installAtMs)
        assertEquals(setOf(snapshot.tags.single().id), repository.readSessionById(result.sessionId)?.tagIds)
    }

    @Test
    fun replacesADeletedTempTagPreservingOtherSnapshotFieldsAndReusesTheLiveTag() {
        val tag = Tag(10, "#temp", isDeleted = true, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
        SnapshotStore.save(
            context, tasks = emptyList(), tags = listOf(tag), closedSessions = emptyList(),
            tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(),
            activeTagStart = emptyList(), tagParents = emptyList(),
        )
        val raw = JSONObject(checkNotNull(SnapshotSqlite.readSnapshot(context))).put("unknown_field", "keep")
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "UPDATE snapshot SET json=? WHERE id=1", arrayOf(raw.toString()),
        )

        val first = QuickSessionRunner.run(context, widgetId) as QuickSessionRunner.Result.Success
        val second = QuickSessionRunner.run(context, widgetId) as QuickSessionRunner.Result.Success

        val tags = checkNotNull(SnapshotStore.load(context)).tags
        assertEquals(2, tags.size)
        assertEquals(tag, tags.single { it.isDeleted })
        val activeTag = tags.single { !it.isDeleted }
        assertEquals("#temp", activeTag.name)
        listOf(first, second).forEach {
            assertEquals(setOf(activeTag.id), repository.readSessionById(it.sessionId)?.tagIds)
        }
        val saved = JSONObject(checkNotNull(SnapshotSqlite.readSnapshot(context)))
        assertEquals("keep", saved.getString("unknown_field"))
    }

    @Test
    fun failureRefreshingWidgetDoesNotReportACommittedSessionAsFailed() {
        val result = QuickSessionRunner.run(context, widgetId, notifyChanged = { error("forced refresh failure") })

        assertTrue(result is QuickSessionRunner.Result.Success)
        assertEquals(1, repository.readRunningSessions().size)
    }

    @Test
    fun anUnboundWidgetCannotCreateASession() {
        val result = QuickSessionRunner.run(context, widgetId + 1)

        assertEquals(QuickSessionRunner.Result.Unavailable, result)
        assertTrue(repository.readRunningSessions().isEmpty())
    }
}
