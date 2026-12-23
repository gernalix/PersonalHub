package com.gernalix.personalhub.soldi

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FinanceInferenceSessionTest {
    @Test
    fun closingRejectsNewWorkAndWaitsForTheRunningNativeCall() = runBlocking {
        val runtime = FakeRuntime()
        val session = FinanceInferenceSession({ runtime }, Dispatchers.Unconfined)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val running = async(Dispatchers.Default) {
            runCatching {
                session.useRuntime {
                    started.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    check(!it.released.isCompleted)
                }
            }
        }

        try {
            withTimeout(5_000) { started.await() }
            session.close()
            session.close()

            assertFalse(runtime.released.isCompleted)
            val refused = runCatching { session.useRuntime { error("Disposed model was reused") } }
            assertTrue(refused.exceptionOrNull() is CancellationException)
        } finally {
            release.countDown()
        }

        withTimeout(5_000) {
            assertTrue(running.await().exceptionOrNull() is CancellationException)
            runtime.released.await()
        }
        assertEquals(1, runtime.closeCount.get())
    }

    @Test
    fun closingDuringInitializationDisposesTheLateModelWithoutRunningInference() = runBlocking {
        val runtime = FakeRuntime()
        val building = CompletableDeferred<Unit>()
        val finishedBuilding = CompletableDeferred<FakeRuntime>()
        val session = FinanceInferenceSession({
            building.complete(Unit)
            finishedBuilding.await()
        }, Dispatchers.Unconfined)
        val running = async {
            runCatching { session.useRuntime { error("Disposed model ran inference") } }
        }

        try {
            withTimeout(5_000) { building.await() }
            session.close()
            assertFalse(runtime.released.isCompleted)
        } finally {
            finishedBuilding.complete(runtime)
        }

        withTimeout(5_000) {
            assertTrue(running.await().exceptionOrNull() is CancellationException)
            runtime.released.await()
        }
        assertEquals(1, runtime.closeCount.get())
    }

    private class FakeRuntime : AutoCloseable {
        val released = CompletableDeferred<Unit>()
        val closeCount = AtomicInteger()

        override fun close() {
            closeCount.incrementAndGet()
            released.complete(Unit)
        }
    }
}
