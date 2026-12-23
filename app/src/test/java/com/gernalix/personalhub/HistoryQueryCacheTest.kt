package com.gernalix.personalhub

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryQueryCacheTest {
    @Test fun equalRequestsShareOneExecutingRead() = runTest {
        val cache = HistoryQueryCache<String, String>(backgroundScope, StandardTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val a = async { cache.load("same") { reads++; release.await(); "page" } }
        runCurrent()
        val b = async { cache.load("same") { error("Duplicate read") } }
        runCurrent()
        assertEquals(1, reads)
        release.complete(Unit)
        assertEquals("page", a.await()); assertEquals("page", b.await())
    }

    @Test fun detachedCallerDoesNotCancelReadAndReopenGetsCompletedResult() = runTest {
        val cache = HistoryQueryCache<String, String>(backgroundScope, StandardTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val screen = async { cache.load("query") { reads++; release.await(); "completed while hidden" } }
        runCurrent()
        screen.cancelAndJoin()
        release.complete(Unit); runCurrent()
        assertEquals("completed while hidden", cache.load("query") { error("Reloaded after reopening") })
        assertEquals(1, reads)
    }

    @Test fun reopeningBeforeCompletionJoinsTheOriginalRead() = runTest {
        val cache = HistoryQueryCache<String, String>(backgroundScope, StandardTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        val screen = async { cache.load("query") { release.await(); "page" } }
        runCurrent(); screen.cancelAndJoin()
        val reopened = async { cache.load("query") { error("Original worker was lost") } }
        runCurrent(); assertFalse(reopened.isCompleted)
        release.complete(Unit); assertEquals("page", reopened.await())
    }

    @Test fun supersededQueuedQueryNeverRunsWhileAnExecutingReadFinishesNormally() = runTest {
        val cache = HistoryQueryCache<String, String>(backgroundScope, StandardTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        val a = async { cache.load("executing") { release.await(); "first" } }
        runCurrent()
        val b = async { cache.load("obsolete") { error("Obsolete queued query executed") } }
        runCurrent()
        val c = async { cache.load("latest") { "last" } }
        runCurrent()
        assertTrue(b.isCancelled)
        release.complete(Unit)
        assertEquals("first", a.await()); assertEquals("last", c.await())
    }

    @Test fun onlyMostRecentCompletedPageIsRetained() = runTest {
        val cache = HistoryQueryCache<String, String>(backgroundScope, StandardTestDispatcher(testScheduler))
        var reads = 0
        suspend fun read(key: String) = cache.load(key) { reads++; key }
        assertEquals("first", read("first")); assertEquals("first", read("first")); assertEquals(1, reads)
        assertEquals("second", read("second")); assertEquals(2, reads)
        assertEquals("first", read("first")); assertEquals(3, reads)
    }

    @Test fun failedReadIsNotCachedAndCanBeRetried() = runTest {
        val worker = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val cache = HistoryQueryCache<String, String>(worker, StandardTestDispatcher(testScheduler))
        try {
            try { cache.load("retry") { error("Synthetic failure") }; fail("Expected failure") }
            catch (_: IllegalStateException) { }
            assertEquals("recovered", cache.load("retry") { "recovered" })
        } finally { cache.close(); worker.cancel() }
    }

    @Test fun closingOwnerCancelsPendingWorkAndDiscardsItsCache() = runTest {
        val cache = HistoryQueryCache<String, String>(backgroundScope, StandardTestDispatcher(testScheduler))
        val waiting = async { cache.load("pending") { awaitCancellation() } }
        runCurrent(); cache.close(); runCurrent()
        assertTrue(waiting.isCancelled)
        try { cache.load("pending") { "must not run" }; fail("Closed owner accepted a read") }
        catch (_: CancellationException) { }
    }
}
