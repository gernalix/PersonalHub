package com.example.multitimetracker.capsules.alerts.public

import com.example.multitimetracker.capsules.alerts.core.matchTimeFenceRuleForEvent
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.model.TimeFenceScope

/** A description of a future runtime effect, not evidence that it was dispatched. */
data class PlannedTimeFenceEffect(
    val rule: TimeFenceRule,
    val event: TimeFenceEvent,
    val title: String,
    val tagNames: Set<String>,
    val firedAtMs: Long,
)

/** Proposed durable rule state assuming all listed effects are reserved for delivery.
 * The caller must record actual dispatch separately; this calculation performs no I/O. */
data class TimeFenceTransitionPlan(
    val rules: List<TimeFenceRule>,
    val effects: List<PlannedTimeFenceEffect>,
)

/** Alerts owns matching and rule changes. Session transitions can calculate their
 * complete DB change before commit, then ask the existing Alerts runtime to emit it. */
object TimeFenceTransitionPolicy {
    fun effectFor(rule: TimeFenceRule, event: TimeFenceEvent, nowMs: Long,
                  tagNameById: Map<Long, String>): PlannedTimeFenceEffect? {
        val match = matchTimeFenceRuleForEvent(rule, event, nowMs, tagNameById) ?: return null
        return PlannedTimeFenceEffect(
            rule = copyRule(rule), event = event.copy(sessionTagIds = event.sessionTagIds.toSet()),
            title = match.title, tagNames = event.sessionTagIds.mapNotNullTo(linkedSetOf()) { tagNameById[it] },
            firedAtMs = nowMs,
        )
    }

    fun ruleAfterAcceptedEffect(rule: TimeFenceRule, nowMs: Long): TimeFenceRule =
        if (rule.scope == TimeFenceScope.ONE_TIME) rule.copy(isEnabled = false, lastFiredAtMs = nowMs)
        else rule.copy(lastFiredAtMs = nowMs)

    fun plan(rules: List<TimeFenceRule>, events: List<TimeFenceEvent>, nowMs: Long,
             tags: List<Tag>): TimeFenceTransitionPlan {
        var proposed = rules.map(::copyRule)
        val effects = mutableListOf<PlannedTimeFenceEffect>()
        val names = tags.associate { it.id to it.name }
        for (event in events) for (id in proposed.map { it.id }) {
            val rule = proposed.first { it.id == id }
            val effect = effectFor(rule, event, nowMs, names) ?: continue
            effects += effect
            val updated = ruleAfterAcceptedEffect(rule, nowMs)
            proposed = proposed.map { if (it.id == id) updated else it }
        }
        return TimeFenceTransitionPlan(proposed, effects.toList())
    }

    private fun copyRule(rule: TimeFenceRule) = rule.copy(
        tagIds = rule.tagIds.toSet(), randomAlertScheduledAtMs = rule.randomAlertScheduledAtMs.toList())
}
