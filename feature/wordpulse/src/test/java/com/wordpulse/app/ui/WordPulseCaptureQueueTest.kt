package com.wordpulse.app.ui

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.wordpulse.app.data.TimeProvider
import com.wordpulse.app.data.HealthConnectAvailability
import com.wordpulse.app.data.NoSleepContextSource
import com.wordpulse.app.data.SleepContextSource
import com.wordpulse.app.data.WordRepository
import com.wordpulse.app.domain.CaptureTextValue
import com.wordpulse.app.domain.PvtSaveState
import com.wordpulse.app.domain.SleepContext
import com.wordpulse.app.domain.TypingAlertAction
import com.wordpulse.app.domain.TypingAlertType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WordPulseCaptureQueueTest {
    @Test fun ignoredCharactersKeepTheDraftAndDoNotRaiseOrReplaceAnAlert() = fixture { _, model, _ ->
        val field = CaptureEditText(ApplicationProvider.getApplicationContext())
        field.onValueChange = model::onCaptureValueChanged
        field.bind(model::bindCaptureField)
        val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
        ime.commitText("abc", 1)
        ime.setSelection(1, 2)
        val original = model.captureDraft
        for (invalid in listOf("A", "1", "?", "é", "🙂")) {
            assertTrue(ime.commitText(invalid, 1))
            assertEquals(original, model.captureDraft)
            assertEquals("abc", field.text.toString())
            assertNull(model.typingAlertState.value)
        }
        ime.commitText("d!2e", 1)
        assertEquals("adec", field.text.toString())
        assertEquals("adec", model.captureDraft.text)
        assertNull(model.typingAlertState.value)
        field.unbind()
    }

    @Test fun aRejectedInsertDoesNotStopLaterWordsAndCanBeRetriedInItsOriginalSession() = fixture { db, viewModel, clock ->
        db.execSQL("""CREATE TRIGGER reject_word BEFORE INSERT ON word_entries
            WHEN NEW.original_word IN ('blocked', 'abandon') BEGIN SELECT RAISE(ABORT,'fixture rejected insert'); END""")
        viewModel.submit("blocked", clock)
        viewModel.submit("abandon", clock)
        viewModel.submit("second", clock)
        viewModel.onCaptureValueChanged(CaptureTextValue("draft"))

        await { db.words() == listOf("second") && viewModel.failedSubmissions.value.size == 2 }
        assertEquals("draft", viewModel.captureDraft.text)
        val (failed, discarded) = viewModel.failedSubmissions.value
        assertEquals("blocked", failed.word)
        assertEquals("abandon", discarded.word)
        viewModel.discardFailedSubmission(discarded.id)
        assertEquals(listOf(failed), viewModel.failedSubmissions.value)

        viewModel.startNewSession()
        val newSessionStart = clock.now
        viewModel.submit("third", clock)
        await { db.words() == listOf("second", "third") }
        assertEquals(newSessionStart, db.capture("third").sessionStart)
        assertNotEquals(db.capture("second").sessionId, db.capture("third").sessionId)

        db.execSQL("DROP TRIGGER reject_word")
        viewModel.onCaptureValueChanged(CaptureTextValue("anotherdraft"))
        viewModel.retryFailedSubmission(failed.id)
        viewModel.retryFailedSubmission(failed.id)
        await { viewModel.typingAlertState.value?.message == "Salvata: blocked" }
        assertEquals(listOf("blocked", "second", "third"), db.words())
        assertEquals(failed.sessionId, db.capture("blocked").sessionId)
        assertEquals(failed.typingMetrics.submittedAtUtcMs, db.capture("blocked").submittedAt)
        assertTrue(viewModel.failedSubmissions.value.isEmpty())
        assertEquals("anotherdraft", viewModel.captureDraft.text)
    }

    @Test fun metricSaveFailureLeavesTheCommittedWordOutOfTheRetryList() = fixture { db, viewModel, clock ->
        db.execSQL("INSERT INTO wordpulse_sessions(id, started_at_utc_ms, ended_at_utc_ms) VALUES('baseline', 100, 12000)")
        repeat(12) { index ->
            val start = 200L + 700L * index
            db.execSQL("""INSERT INTO word_entries(original_word, normalized_word, created_at_utc_ms, session_id,
                typing_started_at_utc_ms, submitted_at_utc_ms, typing_duration_ms, final_character_count,
                inserted_character_count, deleted_character_count, replacement_count, correction_action_count, invalid_input_attempt_count)
                VALUES('sample', 'sample', ?, 'baseline', ?, ?, 600, 6, 6, 0, 0, 0, 0)""",
                arrayOf(start + 600L, start, start + 600L))
        }
        db.execSQL("""CREATE TRIGGER reject_score BEFORE UPDATE OF fatigue_score ON word_entries
            WHEN NEW.original_word='scored' BEGIN SELECT RAISE(ABORT,'fixture rejected metrics'); END""")
        viewModel.submit("scored", clock)
        viewModel.submit("second", clock)

        await { viewModel.typingAlertState.value?.message == "Salvata: second" }
        assertEquals(listOf("scored", "second"), db.words().takeLast(2))
        assertTrue(viewModel.failedSubmissions.value.isEmpty())
        assertTrue(ShadowLog.getLogsForTag("WordPulse").any { it.msg.startsWith("Saved word metrics unavailable") })
    }

    @Test fun deleteDataDoesNotResurrectAFailedWordAlreadyQueuedForRetry() = fixture { db, viewModel, clock ->
        db.execSQL("""CREATE TRIGGER reject_word BEFORE INSERT ON word_entries
            WHEN NEW.original_word='blocked' BEGIN SELECT RAISE(ABORT,'fixture rejected insert'); END""")
        viewModel.submit("blocked", clock)
        await { viewModel.failedSubmissions.value.size == 1 }
        val failed = viewModel.failedSubmissions.value.single()
        db.execSQL("DROP TRIGGER reject_word")
        viewModel.submit("before", clock)
        viewModel.deleteAllData()
        val newSessionStart = clock.now
        viewModel.retryFailedSubmission(failed.id)
        viewModel.submit("after", clock)

        await { viewModel.typingAlertState.value?.message == "Salvata: after" }
        assertEquals(listOf("after"), db.words())
        assertEquals(newSessionStart, db.capture("after").sessionStart)
        assertTrue(viewModel.failedSubmissions.value.isEmpty())
    }

    @Test fun editingTheSavedWordDoesNotReplaceTheDraftTypedWhileSqliteWorks() = fixture { db, viewModel, clock ->
        viewModel.submit("saved", clock)
        await { viewModel.typingAlertState.value?.action is TypingAlertAction.EditSubmission }
        val edit = requireNotNull(viewModel.typingAlertState.value?.action)

        viewModel.onTypingAlertAction(edit)
        viewModel.onTypingAlertAction(edit)
        val draft = CaptureTextValue("newdraft", selectionStart = 2, selectionEnd = 5)
        viewModel.onCaptureValueChanged(draft)
        await { db.words().isEmpty() && viewModel.typingAlertState.value == null }

        assertEquals(draft, viewModel.captureDraft)
        val correction = viewModel.correctionDrafts.value.single()
        assertEquals("saved", correction.word)
        assertEquals(1, db.correctionCount())
        viewModel.resumeCorrectionDraft(correction.token)
        assertEquals(draft, viewModel.captureDraft)
        assertEquals(listOf(correction), viewModel.correctionDrafts.value)

        viewModel.submitCurrent()
        await { db.words() == listOf("newdraft") }
        viewModel.resumeCorrectionDraft(correction.token)
        assertEquals(CaptureTextValue("saved"), viewModel.captureDraft)
        assertTrue(viewModel.correctionDrafts.value.isEmpty())
    }

    @Test fun correctingAnEarlierWordKeepsTheNewerSaveAlertAndReusesAnUntouchedField() = fixture { db, viewModel, clock ->
        viewModel.submit("saved", clock)
        await { viewModel.typingAlertState.value?.action is TypingAlertAction.EditSubmission }
        val edit = requireNotNull(viewModel.typingAlertState.value?.action)
        viewModel.submit("newer", clock)
        viewModel.onTypingAlertAction(edit)

        await { viewModel.captureDraft.text == "saved" }
        assertEquals(listOf("newer"), db.words())
        assertEquals("Salvata: newer", viewModel.typingAlertState.value?.message)
        assertTrue(viewModel.correctionDrafts.value.isEmpty())
    }

    @Test fun rejectedCorrectionKeepsBothInputsAndOffersASafeRetry() = fixture { db, viewModel, clock ->
        viewModel.submit("saved", clock)
        await { viewModel.typingAlertState.value?.action is TypingAlertAction.EditSubmission }
        val edit = requireNotNull(viewModel.typingAlertState.value?.action)
        db.execSQL("""CREATE TRIGGER reject_correction BEFORE INSERT ON correction_events
            BEGIN SELECT RAISE(ABORT,'fixture rejected correction'); END""")
        val draft = CaptureTextValue("draft")
        viewModel.onCaptureValueChanged(draft)
        viewModel.onTypingAlertAction(edit)
        await { viewModel.typingAlertState.value?.type == TypingAlertType.Error }

        assertEquals(listOf("saved"), db.words())
        assertEquals(0, db.correctionCount())
        assertEquals(draft, viewModel.captureDraft)
        assertTrue(viewModel.correctionDrafts.value.isEmpty())
        val retry = requireNotNull(viewModel.typingAlertState.value?.action)
        assertEquals(edit, retry)
        db.execSQL("DROP TRIGGER reject_correction")
        viewModel.onTypingAlertAction(retry)
        await { viewModel.correctionDrafts.value.size == 1 }
        assertTrue(db.words().isEmpty())
        assertEquals(1, db.correctionCount())
        assertEquals(draft, viewModel.captureDraft)

        viewModel.deleteAllData()
        await { viewModel.correctionDrafts.value.isEmpty() }
        assertEquals(0, db.correctionCount())
        assertEquals(CaptureTextValue(), viewModel.captureDraft)
    }

    @Test fun deniedPermissionsClearTheContextAndDiscardAnAlreadyRunningRead() {
        val source = DeferredSleepSource()
        try {
            fixture(source) { _, model, _ ->
                val previous = SleepContext(lastWakeUtcMs = 4_000, lastSleepDurationMs = 25_000_000)
                await { source.reads.size == 1 }
                source.reads[0].complete(previous)
                await { model.sleepIntegrationState.value.sleepContext == previous }
                val pending = startSleepRefresh(model)
                await { source.reads.size == 2 }

                model.onHealthConnectPermissionsResult(emptySet())
                assertNull(model.sleepIntegrationState.value.sleepContext)
                source.reads[1].complete(previous.copy(lastWakeUtcMs = 5_000))
                await { pending.isCompleted }

                val state = model.sleepIntegrationState.value
                assertFalse(state.permissionGranted)
                assertNull(state.sleepContext)
                assertNull(state.error)
            }
        } finally {
            source.completePendingReads()
        }
    }

    @Test fun aSlowObsoleteHealthReadCannotOverwriteTheLatestContext() {
        val source = DeferredSleepSource()
        try {
            fixture(source) { _, model, _ ->
                val previous = SleepContext(lastWakeUtcMs = 4_000, lastSleepDurationMs = 25_000_000)
                await { source.reads.size == 1 }
                source.reads[0].complete(previous)
                await { model.sleepIntegrationState.value.sleepContext == previous }
                val obsolete = startSleepRefresh(model)
                await { source.reads.size == 2 }
                val current = startSleepRefresh(model)
                await { source.reads.size == 3 }

                val latest = previous.copy(lastWakeUtcMs = 6_000)
                source.reads[2].complete(latest)
                await { current.isCompleted && model.sleepIntegrationState.value.sleepContext == latest }
                source.reads[1].complete(previous.copy(lastWakeUtcMs = 5_000))
                await { obsolete.isCompleted }

                assertEquals(latest, model.sleepIntegrationState.value.sleepContext)
                assertTrue(model.sleepIntegrationState.value.permissionGranted)
            }
        } finally {
            source.completePendingReads()
        }
    }

    @Test fun vigilanceResultSurvivesARejectedInsertAndRetrySavesItExactlyOnce() = fixture { db, model, clock ->
        db.execSQL("""CREATE TRIGGER reject_vigilance BEFORE INSERT ON pvt_results
            BEGIN SELECT RAISE(ABORT,'fixture rejected vigilance result'); END""")
        val originalUtc = clock.now
        val origin = SystemClock.elapsedRealtime()
        val main = shadowOf(Looper.getMainLooper())
        model.startPvtTest()
        repeat(100) {
            if (!model.pvtTestState.value.stimulusVisible) main.idleFor(Duration.ofMillis(100))
        }
        assertTrue(model.pvtTestState.value.stimulusVisible)
        clock.now = originalUtc - 10_000
        main.idleFor(Duration.ofMillis(300))
        model.onPvtTap()
        main.idleFor(Duration.ofMillis(180_000 - (SystemClock.elapsedRealtime() - origin)))

        await { model.pvtTestState.value.saveState == PvtSaveState.Failed }
        val pending = model.pvtTestState.value
        assertFalse(pending.active)
        assertTrue(requireNotNull(pending.medianReactionTimeMs) in 300.0..400.0)
        assertEquals(originalUtc, pending.startedAtUtcMs)
        assertEquals(originalUtc + 180_000, pending.endsAtUtcMs)
        assertEquals(0, db.vigilanceCount())
        model.startPvtTest()
        assertEquals(pending, model.pvtTestState.value)

        db.execSQL("DROP TRIGGER reject_vigilance")
        model.retryPvtSave()
        model.retryPvtSave()
        await { model.pvtTestState.value.saveState == PvtSaveState.Idle }
        assertEquals(1, db.vigilanceCount())
        db.query("SELECT duration_ms, median_reaction_time_ms FROM pvt_results").use { row ->
            assertTrue(row.moveToFirst())
            assertEquals(180_000L, row.getLong(0))
            assertEquals(requireNotNull(pending.medianReactionTimeMs), row.getDouble(1), 0.0)
        }
    }

    @Test fun deleteDataDropsAnUnsavedVigilanceResultAndPreventsRetry() = fixture { db, model, clock ->
        db.execSQL("""CREATE TRIGGER reject_vigilance BEFORE INSERT ON pvt_results
            BEGIN SELECT RAISE(ABORT,'fixture rejected vigilance result'); END""")
        model.startPvtTest()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(3))
        await { model.pvtTestState.value.saveState == PvtSaveState.Failed }

        db.execSQL("DROP TRIGGER reject_vigilance")
        model.deleteAllData()
        model.retryPvtSave()
        model.submit("after", clock)
        await { db.words() == listOf("after") }
        assertEquals(PvtSaveState.Idle, model.pvtTestState.value.saveState)
        assertEquals(0, db.vigilanceCount())
    }

    private fun SupportSQLiteDatabase.vigilanceCount(): Int =
        query("SELECT COUNT(*) FROM pvt_results").use { cursor ->
            check(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private fun startSleepRefresh(model: WordPulseViewModel): Job {
        val parent = model.viewModelScope.coroutineContext.job
        val previous = parent.children.toSet()
        model.refreshSleepContext()
        return parent.children.single { it !in previous }
    }

    private fun fixture(
        sleepSource: SleepContextSource = NoSleepContextSource,
        block: (SupportSQLiteDatabase, WordPulseViewModel, TestClock) -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "word-capture-${UUID.randomUUID()}.db"
        val database = PersonalHubDatabase.openTemporary(context, name)
        val store = ViewModelStore()
        try {
            val clock = TestClock()
            val repository = WordRepository(database, clock)
            runBlocking { repository.ensureCurrentSession() }
            val factory = WordPulseViewModelFactory(repository, clock, sleepContextSource = sleepSource)
            val model = ViewModelProvider(store, factory)[WordPulseViewModel::class.java]
            block(database.openHelper.writableDatabase, model, clock)
        } finally {
            store.clear()
            shadowOf(Looper.getMainLooper()).idle()
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun WordPulseViewModel.submit(word: String, clock: TestClock) {
        clock.now += 100
        onCaptureValueChanged(CaptureTextValue(word))
        clock.now += 700
        submitCurrent()
    }

    private fun SupportSQLiteDatabase.words(): List<String> =
        query("SELECT original_word FROM word_entries ORDER BY created_at_utc_ms, id").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun SupportSQLiteDatabase.correctionCount(): Int =
        query("SELECT COUNT(*) FROM correction_events").use { cursor ->
            check(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private data class SavedCapture(val sessionId: String, val sessionStart: Long, val submittedAt: Long)

    private fun SupportSQLiteDatabase.capture(word: String): SavedCapture = query(
        """SELECT entries.session_id, sessions.started_at_utc_ms, entries.submitted_at_utc_ms
            FROM word_entries AS entries JOIN wordpulse_sessions AS sessions ON sessions.id=entries.session_id
            WHERE entries.original_word=?""", arrayOf(word),
    ).use { cursor ->
        check(cursor.moveToFirst())
        SavedCapture(cursor.getString(0), cursor.getLong(1), cursor.getLong(2))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("WordPulse did not reach the expected state", condition())
    }

    private class TestClock : TimeProvider {
        @Volatile var now = 20_000L
        override fun nowUtcMs() = now
    }

    private class DeferredSleepSource : SleepContextSource {
        override val requiredPermissions = setOf("fixture-sleep")
        override fun availability() = HealthConnectAvailability.Available
        override suspend fun hasPermissions() = true
        val reads = CopyOnWriteArrayList<CompletableDeferred<SleepContext?>>()

        override suspend fun readSleepContext(nowUtcMs: Long): SleepContext? = withContext(NonCancellable) {
            val response = CompletableDeferred<SleepContext?>()
            reads += response
            response.await()
        }

        fun completePendingReads() {
            reads.forEach { it.complete(null) }
        }
    }
}
