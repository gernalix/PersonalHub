package com.gernalix.personalhub.workflowysync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyExportStatusStoreTest {
    @Test fun latestFailurePreservesSuccessAcrossStoreRecreationAndRetry() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("workflowy-status-test", Context.MODE_PRIVATE)
        val store = WorkflowyExportStatusStore(prefs)
        assertNull(store.read("alpha").lastAttemptAt)
        assertTrue(store.success("alpha", 1_000L, 11))
        store.failure("alpha", 2_000L, "Workflowy API returned HTTP 429", 3_000L)
        val failed = WorkflowyExportStatusStore(prefs).read("alpha")
        assertEquals(WorkflowySyncOutcome.ERROR, failed.latestOutcome)
        assertEquals(2_000L, failed.lastAttemptAt)
        assertEquals(1_000L, failed.lastSuccessAt)
        assertEquals(11, failed.lastSuccessEntries)
        assertEquals(2_000L, failed.lastErrorAt)
        assertEquals("Workflowy API returned HTTP 429", failed.lastErrorMessage)
        assertEquals(3_000L, failed.retryAt)
        assertTrue(store.success("alpha", 3_000L, 12))
        val retried = store.read("alpha")
        assertEquals(WorkflowySyncOutcome.SUCCESS, retried.latestOutcome)
        assertEquals(3_000L, retried.lastAttemptAt)
        assertEquals(3_000L, retried.lastSuccessAt)
        assertEquals(12, retried.lastSuccessEntries)
        assertEquals(2_000L, retried.lastErrorAt)
        assertNull(retried.retryAt)
    }

    @Test fun firstErrorAndCredentialResetStayWithinProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("workflowy-status-scope-test", Context.MODE_PRIVATE)
        val store = WorkflowyExportStatusStore(prefs)
        store.failure("alpha", 1_000L, "Sync pending; will retry")
        assertNull(store.read("alpha").lastSuccessAt)
        assertEquals(WorkflowySyncOutcome.ERROR, store.read("alpha").latestOutcome)
        assertNull(store.read("beta").latestOutcome)
        assertTrue(store.success("beta", 3_000L, 0))
        store.clear("alpha")
        assertEquals(WorkflowyExportStatus(), store.read("alpha"))
        assertEquals(WorkflowySyncOutcome.SUCCESS, store.read("beta").latestOutcome)
        assertEquals(0, store.read("beta").lastSuccessEntries)
    }

    @Test fun completionTimeIncludesLocalDateAndUtcOffset() {
        val instant = Instant.parse("2026-12-23T23:15:30Z").toEpochMilli()
        assertEquals("2026-12-24 00:15:30 +01:00", formatWorkflowySyncTime(instant, ZoneId.of("Europe/Copenhagen")))
    }
}
