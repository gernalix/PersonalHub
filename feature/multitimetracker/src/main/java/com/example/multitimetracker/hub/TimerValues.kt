package com.example.multitimetracker.hub

import android.content.Context
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.ActiveChainRun
import com.gernalix.personalhub.core.ui.HubTimeFormat
import java.net.URI
import java.util.Locale
import com.example.multitimetracker.R
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*

/** Use saved activity titles only. Generated titles (tags, "Untitled") are not activities. */
fun HubValueBuilder.loadTimerValues(context: Context) = loadTimerValues(context, emptyList(), null, emptyMap())

internal fun HubValueBuilder.loadTimerValues(
    context: Context, chains: List<TaskChain>, activeRun: ActiveChainRun?, tagNames: Map<Long, String>,
) {
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    val byId = mutableMapOf<Long, HubEntityRef>()
    db.query("SELECT id,canonical_id,title,start_ms,end_ms,expected_end_ms FROM sessions WHERE deleted_at_ms IS NULL").use { c ->
        while (c.moveToNext()) {
            val ref = HubEntityRef("timer", "session", c.getString(1))
            val title = c.getString(2).orEmpty().trim()
            val start = c.getLong(3)
            val end = if (c.isNull(4)) null else c.getLong(4)
            val planned = if (c.isNull(5)) null else c.getLong(5)
            val duration = end?.takeIf { it > start }?.let { hubDuration(it - start) }
            byId[c.getLong(0)] = ref
            record(HubValueRecord(ref, title.ifEmpty { context.getString(R.string.senza_titolo) }, duration?.label, start),
                buildList {
                    add(HubValue("timer.activity", title))
                    add(hubField("timer.state", R.string.links_state,
                        context.getString(if (end == null) R.string.links_running else R.string.links_finished)))
                    add(hubField("timer.start", R.string.links_start, HubTimeFormat.pattern(start, "HH:mm")))
                    if (end != null) add(hubField("timer.end", R.string.links_end, HubTimeFormat.pattern(end, "HH:mm")))
                    duration?.let { add(it) }
                    if (planned != null && planned > start) add(hubDuration(planned-start, "timer.planned", R.string.links_planned))
                    add(hubField("timeline.type", R.string.links_entry_type, context.getString(R.string.links_session)))
                }, localId = c.getString(0))
        }
    }
    addChains(chains, activeRun, byId, context::getString, tagNames)
    // Buttons keep their own tags. Do not count the button itself as an event occurrence.
    for ((table, kind) in listOf("quick_event_templates" to "quick_event_template",
        "quick_event_macros" to "quick_event_macro")) {
        db.query("SELECT id,canonical_id,title FROM $table WHERE deleted_at_ms IS NULL").use { c ->
            while (c.moveToNext()) {
                val ref = HubEntityRef("timer", kind, c.getString(1))
                record(HubValueRecord(ref, c.getString(2), destination = null), localId = c.getString(0))
            }
        }
    }
    db.query("""
        SELECT e.id,e.canonical_id,e.title,e.timestamp_ms,t.canonical_id,t.title,m.canonical_id,m.title
        FROM quick_event_entries e LEFT JOIN quick_event_templates t ON t.id=e.template_id
        LEFT JOIN quick_event_macros m ON m.id=e.macro_id
        WHERE e.deleted_at_ms IS NULL
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val ref = HubEntityRef("timer", "quick_event_entry", c.getString(1))
            val title = c.getString(2)
            record(HubValueRecord(ref, title, at = c.getLong(3)), buildList {
                add(hubField("event.name", R.string.links_event_name, title))
                add(hubField("timeline.type", R.string.links_entry_type, context.getString(R.string.links_event)))
                if (!c.isNull(4)) add(HubValue("template", c.getString(5),
                    HubEntityRef("timer", "quick_event_template", c.getString(4))))
                if (!c.isNull(6)) add(HubValue("macro", c.getString(7),
                    HubEntityRef("timer", "quick_event_macro", c.getString(6))))
            }, localId = c.getString(0))
        }
    }
    db.query("""
        SELECT e.canonical_id,f.id,f.label,v.value,upper(v.type) FROM quick_event_entry_field_values v
        JOIN quick_event_entries e ON e.id=v.entry_id
        JOIN quick_event_template_fields f ON f.id=v.field_id AND f.template_id=e.template_id
        WHERE e.deleted_at_ms IS NULL AND upper(v.type) IN ('CHOICE','TEXT','BOOLEAN','NUMBER')
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val definition = c.getString(1)
            val owner = HubEntityRef("timer", "quick_event_entry", c.getString(0))
            eventValues(definition, c.getString(2), c.getString(3), c.getString(4)).forEach { add(owner, it) }
        }
    }
}

internal fun eventValues(id: String, name: String, raw: String, type: String): List<HubValue> = buildList {
    if (id.isBlank()) return@buildList
    add(hubField("event.definition", R.string.links_field, name, id))
    add(hubField("event.type", R.string.links_field_type,
        type.lowercase(Locale.ROOT).replaceFirstChar(Char::uppercase), type))
    val text = raw.trim()
    if (text.isEmpty()) return@buildList
    val key = "event.field.$id"
    val identity = when (type) {
        "NUMBER" -> text.toBigDecimalOrNull()?.stripTrailingZeros()?.toString() ?: return@buildList
        "BOOLEAN" -> text.lowercase(Locale.ROOT)
        "CHOICE" -> text
        else -> hubValueName(text)
    }
    add(HubValue(key, text, HubValueKey.Field(key, id, identity)))
}

internal fun chainRef(id: Long) = HubEntityRef("timer", "chain", id.toString())

/** Chain rows are local. Only the explicit live run associates a step with an actual session. */
internal fun HubValueBuilder.addChains(
    chains: List<TaskChain>, run: ActiveChainRun?, sessions: Map<Long, HubEntityRef>, text: (Int) -> String, tagNames: Map<Long, String>,
) {
    for (chain in chains.filterNot { it.isDeleted }) {
        val owner = chainRef(chain.id)
        record(HubValueRecord(owner, chain.name, chain.steps.joinToString(" → ") { it.name }),
            listOf(HubValue("timer.chain", chain.name)))
        for ((i, step) in chain.steps.withIndex()) {
            val current = if (run != null && run.chainId == chain.id && run.stepIndex == i)
                sessions[run.currentSessionId] else null
            val position = hubField("timer.position", R.string.links_position, (i+1).toString())
            add(owner, position)
            step.tagIds.forEach { id -> tagNames[id]?.let { add(owner, timerTag(id, it)) } }
            add(owner, HubValue("timer.activity", step.name))
            if (current != null) {
                add(current, position)
                add(current, hubField("timer.chain", R.string.links_chain, chain.name))
            }
            val resource = step.link.trim().takeIf(String::isNotBlank) ?: continue
            val parsed = runCatching { URI(resource) }.getOrNull()
            // Match the exact resource, never reveal credentials or query values in a label.
            val domain = parsed?.host?.lowercase(Locale.ROOT)
            val label = when {
                domain != null -> domain + parsed.rawPath.orEmpty()
                parsed?.userInfo != null || '@' in resource -> text(R.string.links_resource)
                else -> resource.substringBefore('?').substringBefore('#')
            }
            val link = hubField("link.resource", R.string.links_resource, label, resource)
            for (record in listOfNotNull(owner, current)) {
                add(record, link)
                if (domain != null) add(record, hubField("link.domain", R.string.links_domain, domain))
            }
        }
    }
}
