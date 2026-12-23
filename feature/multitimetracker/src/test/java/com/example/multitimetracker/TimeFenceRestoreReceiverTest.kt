package com.example.multitimetracker

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.WorkerFactory
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.coroutines.EmptyCoroutineContext
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimeFenceRestoreReceiverTest {
    @Test
    fun incompatibleDatabaseIsPreservedWithoutRestoringTimerState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        file.parentFile!!.mkdirs()
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = 999 }
            val before = file.readBytes()
            val executor = Executor(Runnable::run)
            val worker = TimeFenceRestoreWorker(context, WorkerParameters(
                UUID.randomUUID(), Data.EMPTY, emptySet(), WorkerParameters.RuntimeExtras(), 0, 0,
                executor, EmptyCoroutineContext, WorkManagerTaskExecutor(executor),
                object : WorkerFactory() {
                    override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) = null
                },
                { _, _, _ -> error("No progress expected") },
                { _, _, _ -> error("No foreground work expected") },
            ))
            assertEquals(Result.failure(), worker.doWork())
            org.junit.Assert.assertArrayEquals(before, file.readBytes())
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
            PersonalHubDatabase.get(context).openHelper.writableDatabase
            assertEquals(Result.success(), worker.doWork())
        } finally {
            PersonalHubDatabase.resetForTests()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test
    fun bootAndUpdateReturnWithoutWaitingForDatabaseAndCoalesceRestore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Keep the restore worker queued: this test exercises broadcast dispatch, not alarms.
        WorkManager.initialize(context, Configuration.Builder().setExecutor { }.build())
        val work = WorkManager.getInstance(context)
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            DatabaseGate.access {
                locked.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        }.apply { start() }
        assertTrue(locked.await(2, TimeUnit.SECONDS))
        try {
            val receiver = TimeFenceRestoreReceiver()
            val start = System.nanoTime()
            receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            receiver.onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertTrue("Broadcast waited for the canonical database", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1))
            assertEquals(1, work.getWorkInfosForUniqueWork("timer-restore-active-profile").get(2, TimeUnit.SECONDS).size)
        } finally {
            release.countDown()
            holder.join(2_000)
            work.cancelUniqueWork("timer-restore-active-profile").result.get(2, TimeUnit.SECONDS)
        }
    }
}
