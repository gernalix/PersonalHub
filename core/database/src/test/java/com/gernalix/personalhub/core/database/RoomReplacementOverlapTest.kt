package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoomReplacementOverlapTest {
    @Test fun replacementClosesRoomWithARefreshWaitingAndKeepsOtherWritersFrozen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-replacement-${UUID.randomUUID()}.db"
        val otherName = "room-staged-${UUID.randomUUID()}.db"
        val room = PersonalHubDatabase.openTemporary(context, name)
        val other = PersonalHubDatabase.openTemporary(context, otherName)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val retiredSql = room.openHelper.writableDatabase
            val otherSql = other.openHelper.writableDatabase
            val waitingStarted = CountDownLatch(1)
            val waitingWrite = DatabaseGate.replace {
                room.invalidationTracker.refreshAsync()
                assertTrue("Room must reach the frozen gate before close", awaitRefreshAtGate())

                worker.submit { room.close() }.get(5, TimeUnit.SECONDS)
                assertThrows(CancellationException::class.java) {
                    retiredSql.execSQL("INSERT INTO hub_preferences VALUES('stale', '{}')")
                }

                val write = worker.submit {
                    waitingStarted.countDown()
                    otherSql.execSQL("INSERT INTO hub_preferences VALUES('after_replace', '{}')")
                }
                assertTrue(waitingStarted.await(5, TimeUnit.SECONDS))
                assertThrows(TimeoutException::class.java) { write.get(100, TimeUnit.MILLISECONDS) }
                DatabaseGate.resume()
                assertThrows(TimeoutException::class.java) { write.get(100, TimeUnit.MILLISECONDS) }
                write
            }
            waitingWrite.get(5, TimeUnit.SECONDS)
            otherSql.query("SELECT json FROM hub_preferences WHERE namespace='after_replace'").use {
                assertTrue(it.moveToFirst())
            }
        } finally {
            DatabaseGate.resume()
            worker.shutdownNow()
            room.close()
            other.close()
            context.deleteDatabase(name)
            context.deleteDatabase(otherName)
        }
    }

    private fun awaitRefreshAtGate(): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            if (Thread.getAllStackTraces().values.any { stack ->
                    stack.any { it.className.startsWith("androidx.room.TriggerBasedInvalidationTracker") } &&
                        stack.any { it.className == DatabaseGate::class.java.name && it.methodName in setOf("access", "awaitAccess", "begin") }
                }) return true
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        return false
    }
}
