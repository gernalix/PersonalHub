package com.gernalix.personalhub.core.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.wordpulse.app.data.WordEntry
import com.wordpulse.app.data.WordSession
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class RoomDirectSqlInvalidationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun autocommitAndCompiledWritesRefreshAnOpenDaoFlow() = runBlocking {
        withDatabase { room ->
            val id = addWord(room)
            val sql = room.openHelper.writableDatabase
            val updates = room.wordPulseDao().observeArchive().produceIn(this)
            val writes = AtomicInteger()
            val observer: () -> Unit = { writes.incrementAndGet() }
            try {
                assertEquals("before", withTimeout(3_000) { updates.receive() }.single().originalWord)
                DatabaseGate.addMutationObserver(observer)
                sql.execSQL("UPDATE word_entries SET original_word='direct' WHERE id=?", arrayOf(id))
                assertEquals("direct", withTimeout(3_000) { updates.receive() }.single().originalWord)

                sql.compileStatement("UPDATE word_entries SET original_word=? WHERE id=?").use { statement ->
                    statement.bindString(1, "compiled")
                    statement.bindLong(2, id)
                    assertEquals(1, statement.executeUpdateDelete())
                }
                assertEquals("compiled", withTimeout(3_000) { updates.receive() }.single().originalWord)
                assertNull(withTimeoutOrNull(200) { updates.receive() })
                assertEquals(2, writes.get())
            } finally {
                DatabaseGate.removeMutationObserver(observer)
                updates.cancel()
            }
        }
    }

    @Test fun nestedDirectWritesBecomeVisibleAfterTheOuterCommitAndRollbackStaysHidden() = runBlocking {
        withDatabase { room ->
            val id = addWord(room)
            val sql = room.openHelper.writableDatabase
            val updates = room.wordPulseDao().observeArchive().produceIn(this)
            try {
                assertEquals("before", withTimeout(3_000) { updates.receive() }.single().originalWord)
                sql.beginTransaction()
                try {
                    sql.execSQL("UPDATE word_entries SET original_word='rollback' WHERE id=?", arrayOf(id))
                } finally {
                    sql.endTransaction()
                }
                assertNull(withTimeoutOrNull(200) { updates.receive() })

                sql.beginTransaction()
                try {
                    sql.beginTransactionNonExclusive()
                    try {
                        val values = ContentValues().apply { put("original_word", "committed") }
                        assertEquals(1, sql.update("word_entries", SQLiteDatabase.CONFLICT_ABORT, values, "id=?", arrayOf(id)))
                        sql.setTransactionSuccessful()
                    } finally {
                        sql.endTransaction()
                    }
                    assertTrue(updates.tryReceive().isFailure)
                    sql.setTransactionSuccessful()
                } finally {
                    sql.endTransaction()
                }
                assertEquals("committed", withTimeout(3_000) { updates.receive() }.single().originalWord)
            } finally {
                updates.cancel()
            }
        }
    }

    @Test fun invalidationUsesTheOwningRoomInstanceWithoutDependingOnBackupGeneration() = runBlocking {
        withDatabase { first ->
            withDatabase { second ->
                val table = "since_when_migration_state"
                val firstUpdates = first.invalidationTracker.createFlow(table).produceIn(this)
                val secondUpdates = second.invalidationTracker.createFlow(table).produceIn(this)
                try {
                    assertEquals(setOf(table), withTimeout(3_000) { firstUpdates.receive() })
                    assertEquals(setOf(table), withTimeout(3_000) { secondUpdates.receive() })
                    val sql = second.openHelper.writableDatabase
                    val before = DatabaseVault.readGeneration(sql)
                    sql.execSQL("INSERT INTO since_when_migration_state (`key`, completedAt) VALUES('fixture', 42)")
                    assertEquals(before, DatabaseVault.readGeneration(sql))
                    assertEquals(setOf(table), withTimeout(3_000) { secondUpdates.receive() })
                    assertNull(withTimeoutOrNull(200) { firstUpdates.receive() })
                } finally {
                    firstUpdates.cancel()
                    secondUpdates.cancel()
                }
            }
        }
    }

    private suspend fun addWord(room: PersonalHubDatabase): Long {
        val dao = room.wordPulseDao()
        dao.insertSession(WordSession(id = "fixture", startedAtUtcMs = 1))
        return dao.insertWord(WordEntry(originalWord = "before", normalizedWord = "before", createdAtUtcMs = 2, sessionId = "fixture"))
    }

    private suspend fun withDatabase(block: suspend (PersonalHubDatabase) -> Unit) {
        val name = "room-invalidation-${UUID.randomUUID()}.db"
        val room = PersonalHubDatabase.openTemporary(context, name)
        try {
            block(room)
        } finally {
            room.close()
            context.deleteDatabase(name)
        }
    }
}
