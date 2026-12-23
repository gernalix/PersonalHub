package com.gernalix.personalhub.notifications.capsules.archive

import android.content.Context
import android.service.notification.NotificationListenerService
import com.gernalix.personalhub.notifications.R
import com.gernalix.personalhub.core.ui.HubFieldRole
import java.util.Locale

/** Column names come only from this closed list. All selected values are bound separately. */
internal enum class ArchiveProperty(val role: HubFieldRole, val messageColumn: String? = null) {
    KIND(HubFieldRole.Activity), REASON(HubFieldRole.Status), PROFILE(HubFieldRole.Person),
    CATEGORY(HubFieldRole.Category), MIME(HubFieldRole.Resource), GROUP(HubFieldRole.Group),
    THREAD_TYPE(HubFieldRole.Group, "c.is_group"), THREAD_QUALITY(HubFieldRole.Status,"c.uncertain"),
    RELIABILITY(HubFieldRole.Sender,"i.reliable"), CONFIDENCE(HubFieldRole.Status,"m.confidence"),
    PARTIAL(HubFieldRole.Status,"m.partial")
}

private val mime = Regex("[a-z0-9!&^_.+-]{1,60}/[a-z0-9!&^_.+*-]{1,80}")

internal fun ArchiveEvent.attachmentTypes(): Set<String> = buildSet {
    for (field in listOf("messages", "historicMessages")) {
        val messages = snapshot.optJSONArray(field) ?: continue
        for (i in 0 until messages.length()) {
            val value = messages.optJSONObject(i)?.value("mime")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (mime.matches(value)) add(value)
        }
    }
}

internal fun ArchiveEvent.matchesEvent(link: ArchiveLink): Boolean = when (link.field) {
    null -> snapshot.value("channel") == link.channel && snapshot.value("user") == link.user
    ArchiveProperty.KIND -> kind == link.match
    ArchiveProperty.REASON -> kind == "REMOVED" && reason?.toString() == link.match
    ArchiveProperty.CATEGORY -> snapshot.value("category") == link.match
    ArchiveProperty.PROFILE -> snapshot.value("user") == link.match
    ArchiveProperty.MIME -> link.match in attachmentTypes()
    ArchiveProperty.GROUP -> !snapshot.isNull("isGroup") && snapshot.optBoolean("isGroup").toString() == link.match
    else -> false
}

internal fun ArchiveEvent.eventLink(context: Context) = ArchiveLink(context.getString(kindLabel(kind)), events = true,
    field = ArchiveProperty.KIND, match = kind)

internal fun ArchiveEvent.properties(context: Context): List<ArchiveLink> = buildList {
    fun field(property: ArchiveProperty, label: String, raw: String) {
        if (raw.isNotBlank() && raw.length <= 145 && raw.none(Char::isISOControl))
            add(ArchiveLink(label, events = true, field = property, match = raw))
    }
    val category = snapshot.value("category")
    val name = when (category) {
        "msg" -> R.string.links_category_message
        "email" -> R.string.links_category_mail
        "call" -> R.string.links_category_call
        "alarm" -> R.string.links_category_alarm
        "reminder" -> R.string.links_category_reminder
        else -> null
    }
    field(ArchiveProperty.CATEGORY, name?.let(context::getString) ?: category,category)
    if (!snapshot.isNull("isGroup")) {
        val group = snapshot.optBoolean("isGroup")
        field(ArchiveProperty.GROUP,context.getString(if (group) R.string.group_conversation else R.string.links_individual),group.toString())
    }
    for (format in attachmentTypes()) field(ArchiveProperty.MIME,format,format)
    val profile = snapshot.value("user")
    field(ArchiveProperty.PROFILE,context.getString(R.string.links_profile,profile),profile)
    if (kind == "REMOVED" && reason != null) {
        val label = when (reason) {
            NotificationListenerService.REASON_CLICK -> R.string.links_opened
            NotificationListenerService.REASON_CANCEL -> R.string.links_dismissed
            NotificationListenerService.REASON_CANCEL_ALL -> R.string.links_cleared
            NotificationListenerService.REASON_APP_CANCEL -> R.string.links_cancelled
            NotificationListenerService.REASON_TIMEOUT -> R.string.links_timeout
            else -> null
        }
        field(ArchiveProperty.REASON,label?.let(context::getString) ?: context.getString(R.string.removal_reason, reason),reason.toString())
    }
}

internal fun ConversationRow.properties(context: Context) = buildList {
    fun flag(property: ArchiveProperty, value: Boolean, label: Int) = ArchiveLink(context.getString(label),
        field = property, match = if (value) "1" else "0")
    if (group || !uncertain) add(flag(ArchiveProperty.THREAD_TYPE,group,if(group) R.string.group_conversation else R.string.links_individual))
    if (uncertain) add(flag(ArchiveProperty.THREAD_QUALITY,true,R.string.uncertain_thread))
}

internal fun MessageRow.properties(context: Context): List<ArchiveLink> = buildList {
    val confidenceLabel = when (confidence) {
        "HIGH" -> R.string.confidence_high
        "MEDIUM" -> R.string.confidence_medium
        else -> R.string.confidence_low
    }
    add(ArchiveLink(context.getString(confidenceLabel), field = ArchiveProperty.CONFIDENCE,match = confidence))
    if (partial) add(ArchiveLink(context.getString(R.string.partial_content), field = ArchiveProperty.PARTIAL, match = "1"))
    reliable?.let { certain ->
        add(ArchiveLink(context.getString(if (certain) R.string.links_known_sender else R.string.uncertain_identity),
            field = ArchiveProperty.RELIABILITY, match = if (certain) "1" else "0"))
    }
}
