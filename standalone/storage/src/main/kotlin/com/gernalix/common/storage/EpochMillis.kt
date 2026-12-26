package com.gernalix.common.storage

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** All persisted instants are signed 64-bit Unix milliseconds. Formatting is a presentation operation. */
object EpochMillis {
    fun now(clock: Clock = Clock.systemUTC()): Long = clock.millis()
    fun from(instant: Instant): Long = instant.toEpochMilli()
    fun instant(value: Long): Instant = Instant.ofEpochMilli(value)

    /** Never guess the unit from the number of digits. Call only for an explicitly seconds-based input. */
    fun fromSeconds(seconds: Long): Long = Math.multiplyExact(seconds, 1000L)

    /** JSON integer types are accepted without a lossy Double or text conversion. */
    fun requireInteger(value: Any?): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> throw IllegalArgumentException("Expected integer epoch milliseconds")
    }

    private val format = DateTimeFormatter.ofPattern("EEE d/M/yy HH:mm", Locale.ENGLISH)
    fun display(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        format.withZone(zone).format(instant(epochMs))
}
