package com.example.multitimetracker.capsules.alerts.core

import com.example.multitimetracker.model.TimeFenceRule
import java.util.UUID
import kotlin.random.Random

internal fun randomAlertIdentity(ruleId: Long, savedIdentity: String): String =
    savedIdentity.ifBlank { "timer-alert-$ruleId" }

private const val HOUR_MS = 60 * 60 * 1000L
private const val DAY_MS = 24 * HOUR_MS

enum class RandomAlertWindow(val millis: Long) {
    HOUR(HOUR_MS),
    DAY(DAY_MS);

    companion object {
        fun parse(value: String): RandomAlertWindow =
            entries.firstOrNull { it.name == value } ?: DAY
    }
}

internal fun TimeFenceRule.replanRandomAlerts(
    enabled: Boolean = randomAlertsEnabled,
    count: Int = randomAlertsCount,
    window: RandomAlertWindow = RandomAlertWindow.parse(randomAlertsWindow),
    nextOffsetMs: (Long) -> Long = { Random.nextLong(1L, it + 1L) },
): TimeFenceRule {
    val cleanCount = count.coerceAtLeast(0)
    val plan = copy(
        randomAlertsEnabled = enabled,
        randomAlertsCount = cleanCount,
        randomAlertsWindow = window.name,
        randomAlertScheduledAtMs = emptyList(),
    )
    if (!enabled || cleanCount == 0 || !isEnabled || isDeleted) return plan
    return plan.copy(
        randomAlertIdentity = UUID.randomUUID().toString(),
        randomAlertScheduledAtMs = planRandomAlertInstants(System.currentTimeMillis(), cleanCount, window, nextOffsetMs),
    )
}

internal fun planRandomAlertInstants(
    nowMs: Long,
    count: Int,
    window: RandomAlertWindow,
    nextOffsetMs: (Long) -> Long,
): List<Long> {
    val cleanCount = count.coerceAtLeast(0)
    if (cleanCount == 0) return emptyList()
    val windowMs = window.millis.coerceAtLeast(cleanCount.toLong())
    val values = linkedSetOf<Long>()
    var attempts = 0
    while (values.size < cleanCount && attempts < cleanCount * 8) {
        attempts += 1
        val offset = nextOffsetMs(windowMs).coerceIn(1L, windowMs)
        values.add(nowMs + offset)
    }
    var fallback = nowMs + 1L
    while (values.size < cleanCount) {
        values.add(fallback)
        fallback += 1L
    }
    return values.sorted()
}
