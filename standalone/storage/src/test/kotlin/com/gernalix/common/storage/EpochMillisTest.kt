package com.gernalix.common.storage

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class EpochMillisTest {
    @Test fun millisecondsAreExactAcrossTimeZonesAndAroundTheEpoch() {
        val fixed = Instant.parse("2026-03-29T01:02:03.456Z")
        val rome = ZoneId.of("Europe/Rome")
        val ms = EpochMillis.now(Clock.fixed(fixed, rome))
        assertEquals(fixed, EpochMillis.instant(ms))
        assertEquals(456L, ms % 1000)
        assertEquals("Sun 29/3/26 03:02", EpochMillis.display(ms, rome))
        assertEquals("Sun 29/3/26 01:02", EpochMillis.display(ms, ZoneOffset.UTC))
        for (t in listOf(-2208988800000L, -1L, 0L, 1L, 2147483648001L, 4102444800123L)) {
            assertEquals(t, EpochMillis.from(EpochMillis.instant(t)))
        }
    }

    @Test fun noGuessingUnitsNoFloatingPointOrTextCoercion() {
        assertEquals(1700000000000L, EpochMillis.fromSeconds(1700000000L))
        assertEquals(1234L, EpochMillis.requireInteger(1234))
        assertEquals(1700000000123L, EpochMillis.requireInteger(1700000000123L))
        assertThrows(ArithmeticException::class.java) { EpochMillis.fromSeconds(Long.MAX_VALUE) }
        listOf(null, "123", "2026-01-02", 1.0, 1700000000123.1, true).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { EpochMillis.requireInteger(invalid) }
        }
    }
}
