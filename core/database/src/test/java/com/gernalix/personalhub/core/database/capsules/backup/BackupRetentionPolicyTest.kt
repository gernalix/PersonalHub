package com.gernalix.personalhub.core.database.capsules.backup

import org.junit.Assert.*
import org.junit.Test

class BackupRetentionPolicyTest {
    private val hour = BackupRetentionPolicy.HOUR_MS
    private val day = BackupRetentionPolicy.DAY_MS
    private val now = 100 * day + 12 * hour
    private fun version(id: String, time: Long, bytes: Long = 1000, group: String = "plaintext") =
        BackupVersion(id, id, time, bytes, "0".repeat(64), group)

    @Test fun denseRecentCopiesAreThinnedWhileDailyHistoryAndTwoNewestSurvive() {
        val records = (35 downTo 1).map { version("day$it", now - it * day) } +
            (95 downTo 0).map { version("recent$it", now - it * 15 * 60_000L) }
        val keep = BackupRetentionPolicy.retain(records, now)
        assertTrue(keep.containsAll(listOf("recent0", "recent1")))
        assertFalse(keep.contains("day35"))
        assertTrue(keep.contains("day29"))
        assertTrue(keep.size in 30..56)
        assertTrue(keep.size < records.size)
    }

    @Test fun budgetCanReduceOptionalHistoryButNeverTheTwoNewestCopies() {
        val records = listOf(version("old", now - day, 100), version("previous", now - hour, 100), version("new", now, 100))
        assertEquals(setOf("previous", "new"), BackupRetentionPolicy.retain(records, now, 200))
        assertEquals(setOf("previous", "new"), BackupRetentionPolicy.retain(records, now, 1))
    }

    @Test fun lastCopyForAnOlderKeyAndPlaintextFormatSurvivesRotationAndBudgetPressure() {
        val records = listOf(version("plain", now - 45 * day), version("old-key", now - 40 * day, group = "a".repeat(64)),
            version("new-key-1", now - hour, group = "b".repeat(64)), version("new-key-2", now, group = "b".repeat(64)))
        assertEquals(records.map { it.identity }.toSet(), BackupRetentionPolicy.retain(records, now, 1))
    }

    @Test fun backwardClockCorrectionDefersDeletionRatherThanExpiringValidHistory() {
        val records = (0..5).map { version("v$it", now + it * hour) }
        assertEquals(records.map { it.identity }.toSet(), BackupRetentionPolicy.retain(records, now))
    }

    @Test fun lastPublicationOrderProtectsNewCopiesEvenIfTheirClockIsOlder() {
        val records = listOf(version("first", now - hour), version("second", now), version("last", now - 40 * day))
        assertTrue(BackupRetentionPolicy.retain(records, now, 0).containsAll(listOf("second", "last")))
    }

    @Test fun automaticFrequencyAdaptsToBytesWithoutOverflowOrBlockingManualCommands() {
        assertEquals(15 * 60_000L, BackupRetentionPolicy.automaticInterval(0))
        assertEquals(12 * hour, BackupRetentionPolicy.automaticInterval(BackupRetentionPolicy.BUDGET_BYTES / 2))
        assertEquals(day, BackupRetentionPolicy.automaticInterval(BackupRetentionPolicy.BUDGET_BYTES))
        assertEquals(day, BackupRetentionPolicy.automaticInterval(Long.MAX_VALUE))
    }
}
