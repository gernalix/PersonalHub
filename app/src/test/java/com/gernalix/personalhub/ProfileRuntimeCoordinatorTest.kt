package com.gernalix.personalhub

import com.gernalix.personalhub.capsules.settings.ProfileRestartReason
import com.gernalix.personalhub.capsules.settings.profileRestartReason
import com.gernalix.personalhub.capsules.settings.switchDatabaseProfileAndRestart
import com.gernalix.personalhub.core.database.ImportRolledBack
import com.gernalix.personalhub.core.database.ProfileSwitchRequiresRestart
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRuntimeCoordinatorTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun cancelledProfileSettingsStillRestartsAfterTheDatabaseCommits() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val steps = mutableListOf<String>()
        val job = launch {
            switchDatabaseProfileAndRestart(
                switch = {
                    // Simulate the synchronous file replacement once it has started.
                    withContext(NonCancellable) {
                        entered.complete(Unit)
                        release.await()
                        steps += "committed"
                    }
                    true
                },
                restart = { steps += "restart:$it" },
                dispatcher = StandardTestDispatcher(testScheduler),
            )
        }
        entered.await()
        job.cancel()
        runCurrent()
        release.complete(Unit)
        job.join()

        assertEquals(listOf("committed", "restart:CHANGED"), steps)
    }

    @Test
    fun profileSwitchRestartDoesNotWaitForTheOldUiThread() {
        val caller = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val entered = CountDownLatch(1)
        val releaseSwitch = CountDownLatch(1)
        val callerBlocked = CountDownLatch(1)
        val releaseCaller = CountDownLatch(1)
        val restarted = CountDownLatch(1)
        try {
            runBlocking {
                val job = launch(caller) {
                    switchDatabaseProfileAndRestart(
                        switch = {
                            entered.countDown()
                            check(releaseSwitch.await(5, TimeUnit.SECONDS))
                            true
                        },
                        restart = { restarted.countDown() },
                        dispatcher = worker,
                    )
                }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    launch(caller) {
                        callerBlocked.countDown()
                        check(releaseCaller.await(5, TimeUnit.SECONDS))
                    }
                    assertTrue(callerBlocked.await(5, TimeUnit.SECONDS))
                    releaseSwitch.countDown()
                    assertTrue(restarted.await(5, TimeUnit.SECONDS))
                } finally {
                    releaseSwitch.countDown()
                    releaseCaller.countDown()
                }
                job.join()
            }
        } finally {
            caller.close()
            worker.close()
        }
    }

    @Test
    fun noOpProfileSwitchDoesNotRequestARestart() = runTest {
        switchDatabaseProfileAndRestart(
            switch = { false },
            restart = { error("A no-op must keep the current UI") },
            dispatcher = StandardTestDispatcher(testScheduler),
        )
    }

    @Test
    fun profileHandoffFailuresRestartWithTheCorrectMessageAndSkipTheOldRuntime() = runTest {
        val cause = IllegalStateException("fixture")
        val cases = listOf(
            ImportRolledBack(cause) to ProfileRestartReason.ROLLED_BACK,
            ProfileSwitchRequiresRestart(cause, committed = true) to ProfileRestartReason.CHANGED,
            ProfileSwitchRequiresRestart(cause, committed = false) to ProfileRestartReason.RECOVERY_PENDING,
        )
        for ((failure, reason) in cases) {
            val steps = mutableListOf<String>()
            switchDatabaseProfileAndRestart(
                switch = {
                    ProfileRuntimeCoordinator.retireSwitchRestore(
                        retire = { steps += "retire" },
                        switch = { throw failure },
                        restore = { error("Restart owns the next runtime") },
                        restoreOnSwitchFailure = { profileRestartReason(it) == null },
                    )
                },
                restart = { steps += "restart:$it" },
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            assertEquals(listOf("retire", "restart:$reason"), steps)
        }
    }

    @Test
    fun restoreRunsAfterSuccessfulNoOpSwitch() = runBlocking {
        var retired = 0
        var restored = 0

        val changed = ProfileRuntimeCoordinator.retireSwitchRestore(
            retire = { retired += 1 },
            switch = { false },
            restore = { restored += 1 },
            restoreOnSuccess = { changed -> !changed },
        )

        assertFalse(changed)
        assertEquals(1, retired)
        assertEquals(1, restored)
    }

    @Test
    fun committedSwitchReturnsForRestartWithoutReadingFrozenRuntime() = runBlocking {
        val steps = mutableListOf<String>()
        val changed = ProfileRuntimeCoordinator.retireSwitchRestore(
            retire = { steps += "retire" },
            switch = { steps += "switch"; true },
            restore = { error("Runtime is frozen until the process restarts") },
            restoreOnSuccess = { mounted -> !mounted },
        )
        assertTrue(changed)
        assertEquals(listOf("retire", "switch"), steps)
    }

    @Test
    fun restoreRunsAfterFailedRetireAndPrimaryFailureIsPreserved() = runBlocking {
        val retireFailure = IllegalStateException("retire failed")
        var restored = 0
        var thrown: Throwable? = null

        try {
            ProfileRuntimeCoordinator.retireSwitchRestore(
                retire = { throw retireFailure },
                switch = { true },
                restore = { restored += 1 },
            )
        } catch (failure: Throwable) {
            thrown = failure
        }

        assertSame(retireFailure, thrown)
        assertEquals(1, restored)
    }

    @Test
    fun restoreRunsAfterFailedSwitchAndPrimaryFailureIsPreserved() = runBlocking {
        val switchFailure = IllegalStateException("switch failed")
        var restored = 0
        var thrown: Throwable? = null

        try {
            ProfileRuntimeCoordinator.retireSwitchRestore(
                retire = {},
                switch = { throw switchFailure },
                restore = { restored += 1 },
            )
        } catch (failure: Throwable) {
            thrown = failure
        }

        assertSame(switchFailure, thrown)
        assertEquals(1, restored)
    }

    @Test
    fun restoreFailureIsSuppressedWhenSwitchAlreadyFailed() = runBlocking {
        val switchFailure = IllegalStateException("switch failed")
        val restoreFailure = IllegalStateException("restore failed")
        var thrown: Throwable? = null

        try {
            ProfileRuntimeCoordinator.retireSwitchRestore(
                retire = {},
                switch = { throw switchFailure },
                restore = { throw restoreFailure },
            )
        } catch (failure: Throwable) {
            thrown = failure
        }

        assertSame(switchFailure, thrown)
        assertTrue(thrown.suppressed.contains(restoreFailure))
    }
}
