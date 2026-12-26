package com.gernalix.soldi

import com.gernalix.common.storage.EpochMillis
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal const val SIX_HOURS_MS = 6L * 60 * 60 * 1000
internal const val DAY_MS = 4L * SIX_HOURS_MS
internal const val MAX_ATTEMPTS = 4

/** One reservation covers the complete read across all banks. Failed attempts also count.
 * This device-wide floor is additional to the service's authoritative shared provider budget. */
internal data class BankQuota(
    val attemptsMs: List<Long> = emptyList(),
    val notBeforeMs: Long = 0,
) {
    init {
        require(attemptsMs.size <= MAX_ATTEMPTS && attemptsMs.zipWithNext().all { it.first <= it.second })
        require(attemptsMs.all { it >= 0 } && notBeforeMs >= 0)
    }

    val eligibleMs: Long get() = maxOf(
        notBeforeMs,
        attemptsMs.lastOrNull()?.plusClamped(SIX_HOURS_MS) ?: 0,
        if (attemptsMs.size == MAX_ATTEMPTS) attemptsMs.first().plusClamped(DAY_MS) else 0,
    )

    fun reserve(nowMs: Long): BankQuota? {
        if (nowMs < eligibleMs) return null
        return copy(attemptsMs = attemptsMs.filter { it > nowMs - DAY_MS } + nowMs)
    }

    fun defer(untilMs: Long?) = if (untilMs == null || untilMs <= notBeforeMs) this
        else copy(notBeforeMs = untilMs)
}

private fun Long.plusClamped(durationMs: Long): Long =
    if (this > Long.MAX_VALUE - durationMs) Long.MAX_VALUE else this + durationMs

/** Both delay-seconds and HTTP-date are legal. Never shorten a server hold due to a fast phone clock. */
internal fun serverDeadline(absoluteMs: Long, serverDateMs: Long?, nowMs: Long): Long {
    val server = serverDateMs?.takeIf { it > 0 } ?: return absoluteMs
    return maxOf(absoluteMs, nowMs.plusClamped((absoluteMs - server).coerceAtLeast(0L)))
}

internal fun retryAfterMs(value: String?, serverDateMs: Long?, nowMs: Long): Long? {
    val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (text.all { it in '0'..'9' }) {
        val delay = text.toLongOrNull() ?: return Long.MAX_VALUE
        if (delay > Long.MAX_VALUE / 1000L) return Long.MAX_VALUE
        return nowMs.plusClamped(EpochMillis.fromSeconds(delay))
    }
    val absolute = runCatching {
        EpochMillis.from(ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
    }.getOrNull()?.takeIf { it >= 0 } ?: return null
    return serverDeadline(absolute, serverDateMs, nowMs)
}

internal enum class BankResult {
    NEVER, SAVED, UNCHANGED, LIMITED, RECONNECT, OFFLINE, INCOMPLETE, INVALID, UNAVAILABLE, CANCELLED, WAIT, BUSY,
}

internal class BankFailure(val result: BankResult) : Exception(result.name)
