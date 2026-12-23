package com.wordpulse.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.wordpulse.app.domain.SearchMode
import com.wordpulse.app.domain.SearchSort
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WordSessionTimeEditorTest {
    private fun fixture(block: suspend (PersonalHubDatabase, WordRepository, WordSession, WordEntry) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "word-editor-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try {
            val dao = db.wordPulseDao()
            val session = WordSession(UUID.randomUUID().toString(), 1_000, 10_000)
            dao.insertSession(session)
            val draft = WordEntry(originalWord = "Example", normalizedWord = "example", createdAtUtcMs = 4_000,
                sessionId = session.id, typingStartedAtUtcMs = 2_000, submittedAtUtcMs = 4_000,
                typingDurationMs = 2_000, fatigueScore = 25)
            val word = draft.copy(id = dao.insertWord(draft))
            dao.insertCorrectionEvent(CorrectionEvent(originalWordEntryId = word.id, originalWord = "Example",
                normalizedWord = "example", sessionId = session.id, submittedAtUtcMs = 4_000,
                correctedAtUtcMs = 9_000, correctionLatencyMs = 5_000, actionType = "CORRECTED"))
            block(db, WordRepository(db, object : TimeProvider { override fun nowUtcMs() = 20_000L }), session, word)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun widenedEnvelopePreservesSamplesAndNoopDoesNotWriteHistory() = fixture { db, repo, session, word ->
        val dao = db.wordPulseDao()
        assertEquals(SessionTimeEditResult.Saved, repo.editSessionTimes(session, 500, 11_000))
        val saved = requireNotNull(dao.getSession(session.id))
        assertEquals(session.copy(startedAtUtcMs = 500, endedAtUtcMs = 11_000), saved)
        assertEquals(word, dao.getWordById(word.id))
        db.openHelper.readableDatabase.query("SELECT corrected_at_utc_ms,correction_latency_ms FROM correction_events WHERE session_id=?", arrayOf(session.id)).use {
            assertTrue(it.moveToFirst()); assertEquals(9_000, it.getLong(0)); assertEquals(5_000, it.getLong(1))
        }
        fun events() = db.openHelper.readableDatabase.query("SELECT count(*) FROM mutation_events WHERE entity_type='word_session'").use { it.moveToFirst(); it.getInt(0) }
        assertEquals(2, events())
        assertEquals(SessionTimeEditResult.Saved, repo.editSessionTimes(saved, 500, 11_000))
        assertEquals(2, events())
    }

    @Test fun intervalCannotExcludeTypingStartOrLaterCorrection() = fixture { db, repo, session, _ ->
        assertEquals(SessionTimeEditResult.ExcludesSamples, repo.editSessionTimes(session, 3_000, 10_000))
        assertEquals(SessionTimeEditResult.ExcludesSamples, repo.editSessionTimes(session, 1_000, 8_000))
        assertEquals(SessionTimeEditResult.Invalid, repo.editSessionTimes(session, 11_000, 10_000))
        assertEquals(session, db.wordPulseDao().getSession(session.id))
    }

    @Test fun staleEditorCannotOverwriteNewSessionState() = fixture { db, repo, session, _ ->
        db.wordPulseDao().updateSession(session.copy(endedAtUtcMs = 12_000))
        assertEquals(SessionTimeEditResult.Changed, repo.editSessionTimes(session, 500, 13_000))
        assertEquals(12_000L, db.wordPulseDao().getSession(session.id)?.endedAtUtcMs)
    }

    @Test fun editingPreservesActiveSessionOwnershipAndCannotReopenCompletedSession() = fixture { db, repo, session, _ ->
        val active = repo.startNewSession()
        val state = db.wordPulseDao().getAppState()
        assertEquals(SessionTimeEditResult.Saved, repo.editSessionTimes(active, active.startedAtUtcMs - 1_000, null))
        assertEquals(state, db.wordPulseDao().getAppState())
        val current = requireNotNull(repo.sessionForEdit(active.id))
        assertNull(current.endedAtUtcMs)
        assertEquals(SessionTimeEditResult.Invalid, repo.editSessionTimes(current, current.startedAtUtcMs, 30_000))
        assertEquals(SessionTimeEditResult.Invalid, repo.editSessionTimes(current, 21_000, null))
        assertEquals(SessionTimeEditResult.Invalid, repo.editSessionTimes(session, 1_000, null))
    }

    @Test fun sessionCreationAndResetRollbackWhenReplacementCannotBeInserted() = fixture { db, repo, prior, word ->
        val dao = db.wordPulseDao()
        val active = repo.startNewSession()
        val state = dao.getAppState()
        val sql = db.openHelper.writableDatabase
        fun count(table: String) = sql.query("SELECT count(*) FROM $table").use {
            assertTrue(it.moveToFirst())
            it.getInt(0)
        }
        val historyCount = count("mutation_events")
        sql.execSQL("""CREATE TRIGGER reject_replacement BEFORE INSERT ON wordpulse_sessions
            BEGIN SELECT RAISE(ABORT, 'synthetic replacement fault'); END""")
        for (operation in listOf<suspend () -> Unit>({ repo.startNewSession() }, { repo.deleteAllData() })) {
            val failure = runCatching { operation() }.exceptionOrNull()
            assertTrue(failure.toString(), failure.toString().contains("synthetic replacement fault"))
            assertEquals(state, dao.getAppState())
            assertEquals(active, dao.getSession(active.id))
            assertEquals(prior, dao.getSession(prior.id))
            assertEquals(word, dao.getWordById(word.id))
            assertEquals(1, count("correction_events"))
            assertEquals(historyCount, count("mutation_events"))
            sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        }
        sql.execSQL("DROP TRIGGER reject_replacement")
        repo.deleteAllData()
        val replacement = requireNotNull(dao.getAppState()?.currentSessionId)
        assertTrue(replacement != active.id && replacement != prior.id)
        assertNull(requireNotNull(dao.getSession(replacement)).endedAtUtcMs)
        assertEquals(1, count("wordpulse_sessions"))
        assertEquals(0, count("word_entries"))
        assertEquals(0, count("correction_events"))
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun deletedSessionIsNotRecreated() = fixture { db, repo, session, _ ->
        db.openHelper.writableDatabase.execSQL("DELETE FROM wordpulse_sessions WHERE id=?", arrayOf(session.id))
        assertEquals(SessionTimeEditResult.Missing, repo.editSessionTimes(session, 500, 11_000))
        assertNull(repo.sessionForEdit(session.id))
    }

    @Test fun dashboardRecomputesDateWindowsWhenCollectedAgain() = fixture { db, _, _, _ ->
        var now = 20_000L
        val repo = WordRepository(db, object : TimeProvider { override fun nowUtcMs() = now })
        val dashboard = repo.observeDashboardSnapshot(ZoneOffset.UTC)

        assertEquals(1, dashboard.first().todaysWords)
        assertEquals(0L, dashboard.first().dayStartUtcMs)
        now += 8 * 86_400_000L

        val later = dashboard.first()
        assertEquals(1, later.totalWords)
        assertEquals(0, later.todaysWords)
        assertEquals(0, later.lastSevenDaysWords)
        assertEquals(8 * 86_400_000L, later.dayStartUtcMs)
    }

    @Test fun dashboardSessionChangesIdentityAndWordSummaryTogether() = fixture { db, repo, previousSession, previousWord ->
        val dashboard = repo.observeDashboardSnapshot(ZoneOffset.UTC)
        assertNull(dashboard.first().currentSessionId)
        db.wordPulseDao().upsertAppState(AppStateEntity(currentSessionId = previousSession.id))

        coroutineScope {
            val changes = Channel<DashboardSnapshot>(Channel.UNLIMITED)
            val stream = changes.receiveAsFlow()
            val collector = launch { dashboard.collect(changes::send) }
            try {
                val previous = withTimeout(5_000) { stream.first() }
                assertEquals(previousSession.id, previous.currentSessionId)
                assertEquals(previousSession.startedAtUtcMs, previous.currentSessionStartedAtUtcMs)
                assertEquals(previousWord.createdAtUtcMs, previous.currentSessionLatestWordUtcMs)
                assertEquals(1, previous.currentSessionWords)

                val newSession = repo.startNewSession()
                val empty = withTimeout(5_000) { stream.first { it.currentSessionId == newSession.id } }
                assertEquals(newSession.startedAtUtcMs, empty.currentSessionStartedAtUtcMs)
                assertNull(empty.currentSessionLatestWordUtcMs)
                assertEquals(0, empty.currentSessionWords)

                repo.submitWord("another", newSession.id)
                val updated = withTimeout(5_000) { stream.first { it.currentSessionWords == 1 } }
                assertEquals(newSession.id, updated.currentSessionId)
                assertEquals(newSession.startedAtUtcMs, updated.currentSessionLatestWordUtcMs)
            } finally {
                collector.cancel()
            }
        }
    }

    @Test fun dashboardDateCountsRespectLocalMidnightAndTheRollingWeek() = fixture { db, _, session, _ ->
        val zone = ZoneId.of("Europe/Copenhagen")
        val springTransition = LocalDate.of(2026, 3, 29)
        val today = springTransition.atStartOfDay(zone).toInstant().toEpochMilli()
        val tomorrow = springTransition.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        var now = springTransition.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val weekStart = now - 7 * 86_400_000L
        val dao = db.wordPulseDao()
        dao.insertWords(listOf(weekStart - 1, weekStart, today - 1, today, tomorrow - 1, tomorrow)
            .mapIndexed { index, timestamp ->
                WordEntry(
                    originalWord = "sample$index",
                    normalizedWord = "sample$index",
                    createdAtUtcMs = timestamp,
                    sessionId = session.id,
                )
            })
        val repository = WordRepository(db, object : TimeProvider { override fun nowUtcMs() = now })
        val dashboard = repository.observeDashboardSnapshot(zone)

        val initial = dashboard.first()
        assertEquals(today, initial.dayStartUtcMs)
        assertEquals(2, initial.todaysWords)
        assertEquals(5, initial.lastSevenDaysWords)

        now += 1
        val afterExpiry = dashboard.first()
        assertEquals(2, afterExpiry.todaysWords)
        assertEquals(4, afterExpiry.lastSevenDaysWords)

        now = tomorrow
        val afterMidnight = dashboard.first()
        assertEquals(tomorrow, afterMidnight.dayStartUtcMs)
        assertEquals(1, afterMidnight.todaysWords)
    }

    @Test fun advancedRepositorySearchUsesTheSqlSampleRuleAndKeepsTheCallerLimit() = fixture { db, repo, session, _ ->
        db.wordPulseDao().insertWords(List(125) { index ->
            WordEntry(originalWord = "word$index", normalizedWord = "word$index", createdAtUtcMs = 5_000, sessionId = session.id)
        } + WordEntry(originalWord = "WORD0", normalizedWord = "word0", createdAtUtcMs = 5_000, sessionId = session.id))
        val sql = repo.observeSearchResults("word", SearchMode.Prefix, SearchSort.Alphabetical, limit = 120).first()
        val regex = repo.observeSearchResults("^WORD\\d+$", SearchMode.Regex, SearchSort.Alphabetical, limit = 120).first()

        assertEquals(120, regex.size)
        assertEquals(sql, regex.map { it.copy(distance = null) })
        assertEquals("WORD0", regex.first().sampleOriginalWord)
        assertEquals(2, regex.first().occurrences)
    }

    @Test fun changingOnlyFatigueDoesNotChangeTheArchiveAnalysisInput() = fixture { db, repo, _, word ->
        val before = repo.observeArchive().first()
        coroutineScope {
            val changes = Channel<List<WordArchiveRow>>(Channel.UNLIMITED)
            val collector = launch { repo.observeArchive().collect(changes::send) }
            try {
                assertEquals(before, withTimeout(5_000) { changes.receive() })
                repo.saveFatigueScore(word.id, 73)
                assertEquals(73, db.wordPulseDao().getWordById(word.id)?.fatigueScore)
                assertEquals(before, repo.observeArchive().first())
                assertNull(withTimeoutOrNull(350) { changes.receive() })

                val newWord = WordEntry(originalWord = "Fresh", normalizedWord = "fresh", createdAtUtcMs = 6_000, sessionId = word.sessionId)
                val insertedId = db.wordPulseDao().insertWord(newWord)
                val updated = withTimeout(5_000) { changes.receive() }
                assertEquals(before + WordArchiveRow(insertedId, "Fresh", "fresh", 6_000, word.sessionId), updated)
            } finally {
                collector.cancel()
                changes.close()
            }
        }
    }
}
