package com.gernalix.personalhub

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.history.HistoryAttribute
import com.gernalix.personalhub.core.database.capsules.history.HistoryAttribute.Kind
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.core.ui.HubTimeFormat
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal data class HistoryDetail(
    val caption: Int, val role: HubFieldRole, val selection: HistorySelection, val repeatedOnly: Boolean = false,
)

private fun readableLabel(key: String) = key.substringAfterLast('/').trim().replace('_',' ').replace('-',' ')
    .lowercase(Locale.ROOT).replaceFirstChar(Char::uppercase)

private val visibleValues = setOf("name", "nickname", "title", "company", "city", "street", "country", "nationality",
    "type", "category", "brand", "carrier", "status", "label", "archived", "pinned", "enabled", "prn", "unit",
    "stock_unit", "dose_unit", "frequency_period", "daily_frequency", "forever", "mode", "scope", "trigger", "match_mode",
    "enforcement", "source_type", "merchant", "product", "currency", "transport", "delivery")

/** Never display identifiers, binary payloads, notes, prices or a whole historical snapshot as a link. */
internal fun changedValues(
    module: String, source: String, scope: String, before: String?, after: String?,
): List<HistoryDetail> = buildList {
    fun json(text: String?) = text?.takeIf { it.trimStart().startsWith('{') }
        ?.let { runCatching { JSONObject(it) }.getOrNull() }
    val old = json(before)
    val new = json(after)
    if (scope.isBlank() || (old == null && new == null)) return@buildList
    val keys = old?.keys()?.asSequence()?.toSet().orEmpty() + new?.keys()?.asSequence()?.toSet().orEmpty()
    for (field in keys) {
        if (!HistoryAttribute.isFieldName(field)) continue
        val name = humanFieldLabel(field) ?: continue
        val left = old?.opt(field)
        val right = new?.opt(field)
        if (left == right) continue
        fun emit(property: Kind, caption: Int, label: String, identity: String, type: String = "") {
            val filter = HistoryQueryCapsule.Filter(modules = setOf(module),
                attribute = HistoryAttribute(property, identity, source, scope, field, type))
            add(HistoryDetail(caption, HubFieldRole.Changed, HistorySelection(label,filter),property != Kind.FIELD))
        }
        emit(Kind.FIELD,R.string.links_changed_field,name,field)
        if (field !in visibleValues) continue
        fun value(raw: Any?, side: Kind, caption: Int) {
            val type = when (raw) {
                is String -> "text"
                is Int, is Long -> "integer"
                is Boolean -> raw.toString()
                else -> return
            }
            val value = cleanHumanValue(raw.toString())?.takeIf { it.length <= 120 && it.none(Char::isISOControl) } ?: return
            if (value.contains("://") || '@' in value) return
            val key = if (raw is Boolean) { if (raw) "1" else "0" } else raw.toString()
            val label = if (field == "currency") com.gernalix.personalhub.core.ui.hubCurrencyLabel(value) else value
            emit(side, caption, label, key, type)
        }
        value(left,Kind.BEFORE,R.string.links_before)
        value(right,Kind.AFTER,R.string.links_after)
    }
}

internal fun historyMetadata(context: Context, item: ActivityUiItem): List<HistoryDetail> = buildList {
    if (item.moduleId == "wordpulse") return@buildList
    val source = item.operation?.source.orEmpty()
    fun field(property: Kind, key: String?, caption: Int, role: HubFieldRole,
              label: String? = key?.let(::readableLabel), repeatedOnly: Boolean = false) {
        if (key.isNullOrBlank() || label.isNullOrBlank() || key == "unknown") return
        val filter = HistoryQueryCapsule.Filter(
            modules = if (property == Kind.ENTITY) setOf(item.moduleId) else null,
            attribute = HistoryAttribute(property,key,source))
        add(HistoryDetail(caption, role, HistorySelection(label,filter),repeatedOnly))
    }
    fun group(key: String?) = field(Kind.GROUP,key,R.string.links_group,HubFieldRole.Group,
        context.getString(R.string.links_same_group),true)
    fun undone(value: Boolean) = field(Kind.UNDONE,if (value) "1" else "0",R.string.links_undo,HubFieldRole.Status,
        context.getString(if (value) R.string.links_undone else R.string.links_not_undone))
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(item.occurredAt).atZone(zone).toLocalDate()
    val dayFilter = HistoryQueryCapsule.Filter(fromMs = day.atStartOfDay(zone).toInstant().toEpochMilli(),
        toMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1)
    add(HistoryDetail(R.string.links_date, HubFieldRole.Date,
        HistorySelection(HubTimeFormat.localDate(day,"d MMM yyyy"),dayFilter,item.isRecord)))
    if (item.isRecord) item.navigationRef?.let { ref ->
        val kind = "${ref.moduleId}/${ref.entityKind}"
        add(HistoryDetail(R.string.links_entity_type,HubFieldRole.Type,
            HistorySelection(readableLabel(kind),HistoryQueryCapsule.Filter(entityKind = kind),true)))
    }
    if (source == "semantic") {
        field(Kind.ENTITY,item.eventKind,R.string.links_entity_type,HubFieldRole.Type)
        field(Kind.ORIGIN,item.eventOrigin,R.string.links_origin,HubFieldRole.Source)
        val who = when (item.eventActor) {
            "user" -> context.getString(R.string.links_manual)
            "automation" -> context.getString(R.string.links_automatic)
            else -> item.eventActor?.let(::readableLabel)
        }
        field(Kind.ACTOR,item.eventActor,R.string.links_actor,HubFieldRole.Source,who)
        group(item.semanticTransactionId)
    }
    item.git?.let {
        field(Kind.ENTITY,it.table,R.string.links_entity_type,HubFieldRole.Type)
        field(Kind.ORIGIN,it.source,R.string.links_origin,HubFieldRole.Source)
        group(it.groupId)
        undone(!it.revertedBy.isNullOrBlank())
    }
    item.activity?.let {
        field(Kind.ENTITY,it.entityKind,R.string.links_entity_type,HubFieldRole.Type)
        field(Kind.ORIGIN,it.origin,R.string.links_origin,HubFieldRole.Source)
        field(Kind.STATUS,it.status,R.string.links_status,HubFieldRole.Status)
        if (it.appVersion > 0) field(Kind.VERSION,it.appVersion.toString(),R.string.links_version,HubFieldRole.Application)
        field(Kind.REVERSIBLE,if(it.reversible) "1" else "0",R.string.links_recorded_undo,HubFieldRole.Operation,
            context.getString(if(it.reversible) R.string.links_reversible else R.string.links_fixed))
        undone(it.status == com.gernalix.personalhub.core.database.HubActivityStatus.REVERTED)
        group(it.groupId)
    }
    addAll(item.changes)
}
