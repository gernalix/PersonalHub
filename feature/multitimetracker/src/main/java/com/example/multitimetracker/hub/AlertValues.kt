package com.example.multitimetracker.hub

import android.content.Context
import com.example.multitimetracker.R
import com.example.multitimetracker.capsules.alerts.state.AlertsUiState
import com.example.multitimetracker.model.*
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.alerts.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*

internal fun timerTag(id: Long, name: String) = HubValue("tag", name,
    HubEntityRef("tags", "tag", "${HubTagNamespaces.TIMER_NOW}:$id"), personalTag = true)

internal fun HubValueBuilder.loadAlertValues(context: Context, state: AlertsUiState, places: UnifiedPlaceAlertsSnapshot) {
    val ruleIds = PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
        "SELECT local_key,canonical_id FROM hub_entities WHERE local_table='snapshot.timeFenceRules' AND lifecycle='ACTIVE'"
    ).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) } }
    val tags = state.tags.filterNot { it.isDeleted }.associateBy { it.id }
    fun common(trigger: Int, match: Int, once: Boolean, enabled: Boolean, cooldown: Long) = buildList {
        add(hubField("alert.trigger", R.string.links_trigger, context.getString(trigger)))
        add(hubField("alert.match", R.string.links_match, context.getString(match)))
        add(hubField("alert.scope", R.string.links_scope, context.getString(
            if (once) R.string.alert_scope_one_time else R.string.alert_scope_always)))
        add(hubField("status", R.string.links_state, context.getString(
            if (enabled) R.string.alert_status_enabled else R.string.alert_status_disabled)))
        if (cooldown > 0) add(hubDuration(cooldown, "alert.cooldown", R.string.links_cooldown))
    }
    for (rule in state.timeFenceRules.filterNot { it.isDeleted }) {
        val key = rule.id.toString()
        val canonical = ruleIds[key] ?: continue
        val owner = HubEntityRef("timer", "alert", canonical)
        val fields = common(
            if (rule.trigger == TimeFenceTrigger.ON_START) R.string.alert_trigger_start else R.string.alert_trigger_end,
            if (rule.matchMode == TimeFenceMatchMode.AND) R.string.alert_match_all else R.string.alert_match_any,
            rule.scope == TimeFenceScope.ONE_TIME, rule.isEnabled, rule.cooldownMs,
        )
        record(HubValueRecord(owner, rule.message, context.getString(R.string.alerts_domain_timer)), fields, key)
        val mode = if (rule.delivery == TimeFenceDelivery.PREFENCE) R.string.alert_delivery_prefence else R.string.links_in_app
        add(owner, hubField("alert.mode", R.string.links_delivery, context.getString(mode), rule.delivery.name))
        val frequency = if (rule.randomAlertsEnabled) {
            val window = if (rule.randomAlertsWindow == "HOUR") R.string.random_alerts_per_hour else R.string.random_alerts_per_day
            context.getString(R.string.random_alerts_summary, rule.randomAlertsCount, context.getString(window))
        } else context.getString(R.string.links_per_event)
        add(owner, hubField("alert.frequency", R.string.links_frequency, frequency))
        for (id in rule.tagIds) tags[id]?.let { add(owner, timerTag(id, it.name)) }
    }
    val byPlace = places.places.associateBy { it.uuid }
    val byTag = places.tags.associateBy { it.id }
    for (rule in places.rules.filter { it.deletedAt == null }) {
        val specific = rule.targetKind == AlertTargetKind.ENTITY.name
        val match = when {
            specific -> R.string.alerts_specific_place
            rule.matchMode == AlertMatchMode.ANY.name -> R.string.alert_match_any
            else -> R.string.alert_match_all
        }
        val trigger = when (rule.trigger) {
            AlertTrigger.PLACE_CHECK_IN.name -> R.string.alerts_check_in
            AlertTrigger.PLACE_CHECK_OUT.name -> R.string.alerts_check_out
            AlertTrigger.PLACE_BOTH.name -> R.string.alerts_both
            else -> continue
        }
        val ref = HubEntityRef("places", "alert", rule.id)
        record(HubValueRecord(ref, rule.message, context.getString(R.string.alerts_domain_places)),
            common(trigger, match, rule.scope == AlertScope.ONE_TIME.name, rule.enabled, rule.cooldownMs))
        if (specific) {
            val item = byPlace[rule.entityId]
            if (item != null) add(ref, HubValue("place", item.nickname.ifBlank { item.address.orEmpty() },
                HubEntityRef("places", "place", item.uuid)))
            else add(ref, HubValue("missing", context.getString(R.string.alerts_missing_place)))
        } else for (id in places.targets[rule.id].orEmpty()) {
            byTag[id]?.let { add(ref, HubValue("tag", it.name, HubEntityRef("tags","tag",id), personalTag = true)) }
        }
    }
}
