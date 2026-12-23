package com.gernalix.personalhub

import com.gernalix.personalhub.capsules.settings.DatabaseRestoreRestartReason
import com.gernalix.personalhub.capsules.settings.databaseRestoreAndRestart
import com.gernalix.personalhub.capsules.settings.switchDatabaseProfileAndRestart
import com.gernalix.personalhub.core.database.DatabaseImportRequiresRestart
import com.gernalix.personalhub.core.database.ImportRolledBack
import com.gernalix.personalhub.core.database.capsules.backup.BundleRestoreRequiresRestart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DatabaseRestoreWorkflowTest {
    @Test fun successfulReplacementRestartsWithoutReadingTheOldRuntime() = runTest {
        val events = mutableListOf<String>()
        databaseRestoreAndRestart({ events += "retire" }, { events += "replace" }, { events += "resume" },
            { events += "restart" }, StandardTestDispatcher(testScheduler))
        assertEquals(listOf("retire", "replace", "restart"), events)
    }

    @Test fun failedReplacementRestoresPreviousRuntimeAndPreservesTheOriginalFailure() = runTest {
        val events = mutableListOf<String>()
        val failure = IllegalStateException("fixture failure")
        try {
            databaseRestoreAndRestart({ events += "retire" }, { throw failure }, { events += "resume" },
                { events += "restart" }, StandardTestDispatcher(testScheduler))
            fail()
        } catch (error: IllegalStateException) {
            assertEquals(failure.message, error.message)
            assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
        }
        assertEquals(listOf("retire", "resume"), events)
    }

    @Test fun partialRetirementFailureRestoresRuntimeWithoutReplacingData() = runTest {
        val events = mutableListOf<String>()
        try {
            databaseRestoreAndRestart({ events += "retire"; error("fixture") }, { events += "replace" },
                { events += "resume" }, { events += "restart" }, StandardTestDispatcher(testScheduler))
            fail()
        } catch (_: IllegalStateException) { }
        assertEquals(listOf("retire", "resume"), events)
    }

    @Test fun committedHandoffFailureRestartsWithoutResumingFrozenWriters() = runTest {
        val events = mutableListOf<String>()
        databaseRestoreAndRestart({ events += "retire" }, { throw BundleRestoreRequiresRestart(IllegalStateException("fixture")) },
            { events += "resume" }, { events += "restart" }, StandardTestDispatcher(testScheduler))
        assertEquals(listOf("retire", "restart"), events)
    }

    @Test fun cancelledScreenCannotCancelTheRestartAfterAReplacementHasStarted() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val job = launch {
            databaseRestoreAndRestart({ events += "retire" }, {
                entered.complete(Unit); release.await(); events += "replace"
            }, { events += "resume" }, { events += "restart" }, StandardTestDispatcher(testScheduler))
        }
        entered.await()
        job.cancel(); runCurrent()
        assertFalse(job.isCompleted)
        release.complete(Unit); job.join()
        assertEquals(listOf("retire", "replace", "restart"), events)
    }

    @Test fun profileSwitchWaitsForTheRestoreRestartHandoff() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val restore = launch {
            databaseRestoreAndRestart(
                retire = { events += "retire" },
                replace = { release.await(); events += "replace" },
                resumePrevious = { error("Unexpected resume") },
                restart = { events += "restore restart" },
                dispatcher = dispatcher,
            )
        }
        runCurrent()
        val switch = launch {
            switchDatabaseProfileAndRestart(
                switch = { events += "switch"; true },
                restart = { events += "profile restart" },
                dispatcher = dispatcher,
            )
        }
        runCurrent()
        assertEquals(listOf("retire"), events)
        release.complete(Unit)
        restore.join()
        switch.join()
        assertEquals(listOf("retire", "replace", "restore restart", "switch", "profile restart"), events)
    }

    @Test fun fatalFailureDoesNotReadAnUncertainWriterGraph() = runTest {
        val fatal = AssertionError("fatal fixture")
        val events = mutableListOf<String>()
        try {
            databaseRestoreAndRestart({ events += "retire" }, { throw fatal }, { events += "resume" },
                { events += "restart" }, StandardTestDispatcher(testScheduler))
            fail()
        } catch (error: AssertionError) {
            assertEquals(fatal.message, error.message)
            assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === fatal })
        }
        assertEquals(listOf("retire"), events)
    }


    @Test fun legacyRollbackRestartsWithRollbackMessageWithoutResumingStaleObjects() = runTest {
        val events = mutableListOf<String>()
        databaseRestoreAndRestart({ events += "retire" }, { throw ImportRolledBack(IllegalStateException("fixture")) },
            { events += "resume" }, { events += "restart:$it" }, StandardTestDispatcher(testScheduler))
        assertEquals(listOf("retire", "restart:ROLLED_BACK"), events)
    }

    @Test fun successfulReplacementUsesTheSuccessRestartMessage() = runTest {
        var reason: DatabaseRestoreRestartReason? = null
        databaseRestoreAndRestart({}, {}, {}, { reason = it }, StandardTestDispatcher(testScheduler))
        assertEquals(DatabaseRestoreRestartReason.IMPORTED, reason)
    }

    @Test fun committedBundleHandoffUsesTheSuccessRestartMessage() = runTest {
        var reason: DatabaseRestoreRestartReason? = null
        databaseRestoreAndRestart({}, { throw BundleRestoreRequiresRestart(IllegalStateException("fixture")) }, {},
            { reason = it }, StandardTestDispatcher(testScheduler))
        assertEquals(DatabaseRestoreRestartReason.IMPORTED, reason)
    }

    @Test fun standaloneImportRestartUsesTheDatabaseOutcomeWithoutReadingFrozenWriters() = runTest {
        val cases = listOf(
            true to DatabaseRestoreRestartReason.IMPORTED,
            false to DatabaseRestoreRestartReason.RECOVERY_PENDING,
        )
        for ((committed, reason) in cases) {
            val events = mutableListOf<String>()
            databaseRestoreAndRestart(
                retire = { events += "retire" },
                replace = { throw DatabaseImportRequiresRestart(IllegalStateException("fixture"), committed) },
                resumePrevious = { error("The next process must read the database") },
                restart = { events += "restart:$it" },
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            assertEquals(listOf("retire", "restart:$reason"), events)
        }
    }

    @Test fun restartDoesNotWaitForABlockedCallerDispatcher() {
        val caller = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val entered = CountDownLatch(1)
        val finishReplacement = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val unblockCaller = CountDownLatch(1)
        val restarted = CountDownLatch(1)
        try { runBlocking {
            val job = launch(caller) {
                databaseRestoreAndRestart({}, {
                    entered.countDown(); check(finishReplacement.await(5, TimeUnit.SECONDS))
                }, {}, { restarted.countDown() }, worker)
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                launch(caller) { blocked.countDown(); check(unblockCaller.await(5, TimeUnit.SECONDS)) }
                assertTrue(blocked.await(5, TimeUnit.SECONDS))
                finishReplacement.countDown()
                assertTrue(restarted.await(5, TimeUnit.SECONDS))
            } finally { finishReplacement.countDown(); unblockCaller.countDown() }
            job.join()
        } } finally { caller.close(); worker.close() }
    }
}
