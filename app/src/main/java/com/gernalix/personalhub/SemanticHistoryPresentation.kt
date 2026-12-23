package com.gernalix.personalhub

import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEvent
import org.json.JSONObject

/** One human row per recorded application intention. Unknown facts stay in Audit. */
internal data class SemanticHistoryRow(
    val transactionId: String,
    val occurredAt: Long,
    val module: String,
    val text: HumanActivityText,
    val events: List<MutationEvent>,
    val primaryEvent: MutationEvent,
)

internal fun semanticHistoryRows(events: List<MutationEvent>): List<SemanticHistoryRow> =
    events.groupBy(MutationEvent::transactionId).mapNotNull { (transactionId, group) ->
        val visible = group
        val rendered = visible.mapNotNull { event -> renderSemanticEvent(event)?.let { event to it } }
        val primary = rendered.maxByOrNull { (event, _) -> semanticPriority(event) } ?: return@mapNotNull null
        val text = primary.second
        val detail = rendered.flatMap { (event, text) ->
            listOfNotNull(text.title.takeIf { event.eventId != primary.first.eventId }, text.detail)
        }.distinct().take(4).joinToString(" · ").takeIf(String::isNotBlank)
        SemanticHistoryRow(
            transactionId = transactionId,
            occurredAt = group.maxOf(MutationEvent::occurredAt),
            module = primary.first.module,
            text = HumanActivityText(
                title = text.title,
                detail = detail,
                searchText = rendered.joinToString(" ") { it.second.searchText },
            ),
            events = group.sortedBy(MutationEvent::sequence),
            primaryEvent = primary.first,
        )
    }.sortedWith(compareByDescending<SemanticHistoryRow> { it.occurredAt }.thenByDescending { it.transactionId })

private fun semanticPriority(event: MutationEvent): Int = when (event.eventType) {
    "workflowy.link.assigned", "workflowy.link.unlinked" -> 110
    "timer.session.started", "timer.session.stopped", "timer.session.edited", "timer.session.deleted", "timer.session.restored" -> 100
    "substances.intake.created", "substances.intake.updated", "substances.intake.deleted" -> 90
    "substances.prescription.created", "substances.prescription.updated", "substances.prescription.deleted" -> 85
    "people.person.created", "people.person.deleted", "people.person.archived" -> 85
    "timer.session.created", "timer.session.updated", "timer.session.deleted" -> 80
    "timer.session.tag_added", "timer.session.tag_removed" -> 75
    "people.field.created", "people.field.updated", "people.field.deleted" -> 70
    "people.custom_field_definition.created", "people.custom_field_definition.updated", "people.custom_field_definition.deleted" -> 71
    "places.place.created", "places.place.updated", "places.place.deleted" -> 60
    "tags.tag.created", "tags.tag.updated", "tags.tag.deleted" -> 50
    else -> 10
}

private fun renderSemanticEvent(event: MutationEvent): HumanActivityText? {
    // Runtime receipts belong to Audit; the owning start/stop remains the human row.
    if (event.actorSource == "timer_session_transition_runtime") return null
    val before = event.beforeJson?.let(::JSONObject)
    val after = event.afterJson?.let(::JSONObject)
    val context = JSONObject(event.contextJson)
    val rawName = semanticString(context, "name")
        ?: semanticString(after, "name")
        ?: semanticString(before, "name")
        ?: semanticString(after, "title")
        ?: semanticString(before, "title")
    val name = cleanHumanValue(rawName?.removePrefix("Workflowy · "))
    if (name == null) {
        if (event.eventType == "timer.session.restored") {
            val title = when (context.optString("undone_command")) {
                "start", "start_random", "start_chain" -> "Cancelled session start"
                "edit_metadata" -> "Undid session edit"
                "delete" -> "Restored deleted session"
                else -> "Resumed session"
            }
            return HumanActivityText(title, null, title)
        }
        val verb = when (event.eventType.substringAfterLast('.')) {
            "started" -> "Started"
            "stopped" -> if (context.optBoolean("ignored_short")) "Discarded short" else "Stopped"
            "created", "added" -> if (event.entityType == "intake") "Recorded" else "Created"
            "deleted", "removed" -> "Deleted"
            else -> "Updated"
        }
        val subject = event.entityType.replace('_', ' ')
        val title = "$verb $subject"
        return HumanActivityText(title, null, title)
    }
    val quoted = "“$name”"
    val customTitle = semanticString(context, "field_title")?.let(::cleanHumanValue)
    val title = when (event.eventType) {
        "app.version.updated", "android.system.observed", "android.system.updated",
        "android.mainline.observed", "android.mainline.updated" -> name
        "workflowy.link.assigned" ->
            if (name == "Workflowy") "Linked Workflowy node" else "Linked $quoted to Workflowy"
        "workflowy.link.unlinked" ->
            if (name == "Workflowy") "Removed Workflowy link" else "Removed Workflowy link for $quoted"
        "timer.session.created" -> "Created session $quoted"
        "timer.session.started" -> if (!context.isNull("start_expiry")) "Completed timed session $quoted" else "Started session $quoted"
        "timer.session.stopped" -> if (context.optBoolean("ignored_short")) "Discarded short session $quoted" else "Stopped session $quoted"
        "timer.session.edited" -> if (!context.isNull("metadata_expiry") || !context.isNull("native_completion")) "Completed timed session $quoted" else "Updated session $quoted"
        "timer.session.restored" -> when (context.optString("undone_command")) {
            "start", "start_random", "start_chain" -> "Cancelled session start $quoted"
            "edit_metadata" -> "Undid session edit $quoted"
            "delete" -> "Restored deleted session $quoted"
            else -> "Resumed session $quoted"
        }
        "timer.chain.definition_created" -> "Created chain $quoted"
        "timer.chain.edited" -> "Updated chain $quoted"
        "timer.chain.definition_deleted" -> "Deleted chain $quoted"
        "timer.chain.definition_restored" -> "Restored chain $quoted"
        "timer.chain.definition_undone" -> "Undid chain change $quoted"
        "timer.chain.purged" -> "Permanently deleted chain $quoted"
        "timer.chain.stopped" -> "Stopped chain $quoted"
        "timer.chain.restored" -> "Restored chain $quoted"
        "timer.session.deleted" -> "Deleted session $quoted"
        "timer.session.tag_added", "timer.session.tag_removed" -> {
            val tag = semanticString((after ?: before)?.optJSONObject("tag"), "name")?.let(::cleanHumanValue) ?: return null
            val verb = if (event.eventType.endsWith("tag_added")) "Added" else "Removed"
            val direction = if (verb == "Added") "to" else "from"
            "$verb tag “$tag” $direction session $quoted"
        }
        "timer.session.updated" -> {
            if (before?.has("title") == true && after?.has("title") == true) {
                val old = cleanHumanValue(before.optString("title")) ?: return null
                "Renamed session “$old” to $quoted"
            } else "Updated session $quoted"
        }
        "substances.intake.created" -> {
            val dose = after?.let(::intakeTotal)
            val unit = semanticString(after, "dose_unit")?.let(::cleanHumanValue)
            if (dose == null) "Recorded intake of $quoted"
            else "Recorded $dose${unit?.let { " $it" }.orEmpty()} of $quoted"
        }
        "substances.intake.updated" -> "Updated intake of $quoted"
        "substances.intake.deleted" -> "Deleted intake of $quoted"
        "substances.substance.created" -> "Created substance $quoted"
        "substances.prescription.created" -> "Created prescription for $quoted"
        "substances.prescription.updated" -> "Updated prescription for $quoted"
        "substances.prescription.deleted" -> "Deleted prescription for $quoted"
        "substances.substance.deleted" -> "Deleted substance $quoted"
        "substances.substance.updated" -> {
            if (before?.has("stock_current") == true && after?.has("stock_current") == true) {
                "Updated quantity of $quoted from ${before.opt("stock_current")} to ${after.opt("stock_current")}"
            } else "Updated substance $quoted"
        }
        "places.place.created" -> "Created place $quoted"
        "places.place.updated" -> "Updated place $quoted"
        "places.place.deleted" -> "Deleted place $quoted"
        "tags.tag.created" -> "Created tag $quoted"
        "tags.tag.updated" -> "Updated tag $quoted"
        "tags.tag.deleted" -> "Deleted tag $quoted"
        "people.person.created" -> "Created person $quoted"
        "people.person.deleted" -> "Deleted person $quoted"
        "people.person.archived" -> "Archived person $quoted"
        "people.custom_field_definition.created" -> "Created custom field $quoted"
        "people.custom_field_definition.updated" -> "Updated custom field $quoted"
        "people.custom_field_definition.deleted" -> "Deleted custom field $quoted"
        "people.field.deleted" -> when {
            customTitle != null -> "Removed $customTitle from $quoted"
            before?.optString("field_type") == "first_name" -> "Removed first name from $quoted"
            before?.optString("field_type") == "last_name" -> "Removed last name from $quoted"
            else -> "Deleted $quoted"
        }
        "people.field.created" -> if (customTitle != null) "Added $customTitle to $quoted" else if (after?.optString("field_type") == "name") "Created person $quoted" else return null
        "people.field.updated" -> if (customTitle != null) "Updated $customTitle for $quoted" else if (after?.has("value") == true && before?.has("value") == true) "Updated person $quoted" else return null
        "money.transaction.created" -> "Recorded transaction $quoted"
        "money.transaction.updated" -> "Updated transaction $quoted"
        "money.transaction.deleted" -> "Deleted transaction $quoted"
        else -> {
            val verb = when (event.eventType.substringAfterLast('.')) {
                "created", "added" -> "Created"
                "deleted", "removed" -> "Deleted"
                else -> "Updated"
            }
            "$verb $quoted"
        }
    }
    val changes = if (before != null && after != null) before.keys().asSequence().mapNotNull { key ->
        val label = when {
            customTitle != null && key == "value" -> "Value"
            event.entityType == "custom_field_definition" && key == "kind" -> "Type"
            else -> semanticFieldLabel(key)
        } ?: return@mapNotNull null
        val old = cleanHumanValue(before.opt(key)?.toString())
        val new = cleanHumanValue(after.opt(key)?.toString())
        if (old == null && new == null) null else "$label: ${old ?: "—"} → ${new ?: "—"}"
    }.take(3).toList().joinToString(" · ").takeIf(String::isNotBlank) else null
    return HumanActivityText(title, changes, listOfNotNull(title, changes).joinToString(" "))
}

// Creation events are complete snapshots. Older intakes may represent several units.
private fun intakeTotal(snapshot: JSONObject): String? {
    val dose = snapshot.optDouble("dose")
    val count = if (snapshot.has("quantity")) snapshot.optDouble("quantity") else 1.0
    if (!dose.isFinite() || dose <= 0.0 || !count.isFinite() || count <= 0.0) return null
    return (dose.toBigDecimal() * count.toBigDecimal()).stripTrailingZeros().toPlainString()
}

private fun semanticString(json: JSONObject?, key: String): String? =
    json?.opt(key)?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf(String::isNotBlank)

private fun semanticFieldLabel(key: String): String? = when (key) {
    "name", "title", "nickname" -> "Name"
    "address" -> "Address"
    "notes", "description" -> "Notes"
    "amount" -> "Amount"
    "currency" -> "Currency"
    "stock_current", "quantity" -> "Quantity"
    "dose", "dose_per_intake" -> "Dose"
    "remaining_doses" -> "Remaining doses"
    "package_dose_count" -> "Package doses"
    "dose_mg" -> "Dose (mg)"
    "quantity_prescribed" -> "Prescribed quantity"
    "dose_unit", "stock_unit" -> "Unit"
    "archived" -> "Archived"
    "android_version" -> "Versione Android"
    "build_id" -> "Build"
    "security_patch" -> "Security patch"
    "patch_level" -> "Patch Google Play System"
    "pinned" -> "Pinned"
    else -> null
}
