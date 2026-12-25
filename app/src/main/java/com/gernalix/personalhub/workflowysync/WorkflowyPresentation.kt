package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyLinkPolicy
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.Locale

internal fun elapsed(start: Long?, end: Long?): String? {
    if (start == null || end == null || end < start) return null
    val diff = Duration.between(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end))
    val hours = diff.toHours()
    val minutes = diff.toMinutes() % 60
    return when {
        diff.isZero -> "0m"
        diff.seconds == 0L -> "<1s"
        diff.seconds < 60 -> "${diff.seconds}s"
        hours == 0L -> "${minutes}m"
        minutes == 0L -> "${hours}h"
        else -> "${hours}h ${minutes}m"
    }
}

internal fun money(amount: BigDecimal, code: String, signed: Boolean = true): String {
    val currency = code.trim().uppercase(Locale.ROOT)
    val scale = runCatching { Currency.getInstance(currency).defaultFractionDigits }.getOrNull()
        ?.takeIf { it in 0..4 } ?: 2
    val symbols = DecimalFormatSymbols(Locale.ROOT).apply { decimalSeparator = ','; groupingSeparator = '.' }
    val format = DecimalFormat("#,##0", symbols).apply {
        minimumFractionDigits = scale
        maximumFractionDigits = scale
        roundingMode = RoundingMode.HALF_UP
    }
    val sign = when {
        amount.signum() < 0 -> "−"
        signed && amount.signum() > 0 -> "+"
        else -> ""
    }
    return (sign + format.format(amount.abs()) + " " + currency).trimEnd()
}

internal data class VisiblePart(val key: String, val title: String, val group: String? = null)
internal data class VisibleEntry(val title: String, val parts: List<VisiblePart>)

internal val collections = linkedMapOf(
    SyncModule.PEOPLE to linkedMapOf("person" to "Directory", "initiative" to "Initiatives"),
    SyncModule.TIMER to linkedMapOf("session" to "Sessions", "quick_event_entry" to "Quick events"),
    SyncModule.PLACES to linkedMapOf("place" to "Saved places", "visit" to "Visits"),
    SyncModule.FINANCE to linkedMapOf("transaction" to "Transactions"),
    SyncModule.SEX to linkedMapOf("encounter" to "Encounters"),
)

/** A mirror has the same title everywhere. Keep native dates in the expansion, never in the clock. */
internal class WorkflowyPresentation(
    private val zone: ZoneId,
    private val scope: String,
    private val entries: Map<String, SyncEntry>,
    private val ids: Map<String, String>,
) {
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val exact = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private val short = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)
    private val long = DateTimeFormatter.ofPattern("d MMM uuuu HH:mm", Locale.ENGLISH)
    private val dateLabel = DateTimeFormatter.ofPattern("EEE, MMM d, uuuu", Locale.ENGLISH)
    private fun time(value: Long) = Instant.ofEpochMilli(value).atZone(zone)
    private fun escape(raw: String) = raw.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")
    private fun plain(value: String) = escape(WorkflowyLabels.text(value, zone).replace(Regex("[\\r\\n\\t]+"), " ").trim())
    private fun link(url: String, label: String) = "<a href=\"${escape(url)}\">${plain(label)}</a>"
    fun contactLink(entry: SyncEntry): String =
        link(WorkflowyLinkPolicy.deepLink(ids.getValue(entry.key)), entry.title)
    private fun parts(vararg labels: String?) = labels.filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")

    private fun interval(entry: SyncEntry): String? {
        val start = entry.timestamp?.let(::time) ?: return null
        val end = entry.endTimestamp?.let(::time) ?: return clock.format(start)
        if (start.toLocalDate() != end.toLocalDate()) {
            val format = if (start.year == end.year) short else long
            return "${format.format(start)} → ${format.format(end)}"
        }
        return "${clock.format(start)}–${clock.format(end)}"
    }

    fun title(entry: SyncEntry, person: String?, place: String?): String {
        val text = when (entry.kind) {
            "initiative" -> when (entry.title) {
                "SELF" -> "I contacted ${person ?: "someone"}"
                "OTHER" -> "${person ?: "Someone"} contacted me"
                else -> parts("Contact", person)
            }
            "visit" -> parts(when (entry.title) {
                "CHECK_IN" -> "Check-in"
                "CHECK_OUT" -> "Check-out"
                else -> "Visit"
            }, place)
            "encounter" -> person?.let { "With $it" } ?: "Encounter"
            else -> plain(entry.title).ifBlank { collections.getValue(entry.module).getValue(entry.kind) }
        }
        val period = interval(entry)?.let { "<b>$it</b>" }
        val duration = if (entry.kind == "session" && entry.endTimestamp == null) {
            "<span class=\"colored c-teal\">In progress</span>"
        } else elapsed(entry.timestamp, entry.endTimestamp)?.let(::escape)
        val tags = entry.tags.map { WorkflowyLabels.text(it, zone).replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').take(80) }
            .filter { it.isNotBlank() && !it.equals("ph", true) && "#$it" !in text.split(' ') }
            .distinct().sorted().joinToString("") { " #$it" }
        return parts(period, text, duration) + tags
    }

    private fun date(value: LocalDate): String {
        val attrs = "startYear=\"${value.year}\" startMonth=\"${value.monthValue}\" startDay=\"${value.dayOfMonth}\""
        return "<time $attrs>${dateLabel.format(value)}</time>"
    }

    fun render(entry: SyncEntry, dayLinks: Map<String, String>): VisibleEntry {
        val targets = entry.related.mapNotNull(entries::get)
        fun related(kind: String): String? = targets.singleOrNull { it.kind == kind }?.let {
            ids[it.key]?.let { id -> link(WorkflowyLinkPolicy.deepLink(id), it.title) }
        }
        val person = related("person")
        val place = related("place")
        val body = buildList {
            if (entry.kind == "person") {
                for (target in targets.filter { it.kind == "place" }) {
                    val id = ids[target.key] ?: continue
                    add(VisiblePart("address/${target.key}", "Address · " +
                        link(WorkflowyLinkPolicy.deepLink(id), target.title), "Contact details"))
                }
                for (target in targets.filter { it.kind == "person" && it.key in ids }) {
                    add(VisiblePart("contact/${target.key}", "Contact · " + contactLink(target), "Contact details"))
                }
            }
            if (entry.kind == "transaction") {
                val line = listOfNotNull(person?.let { "With $it" }, place?.let { if (person == null) "At $it" else "at $it" })
                if (line.isNotEmpty()) add(VisiblePart("with", line.joinToString(" ")))
            }
            if (entry.kind == "encounter" && place != null) add(VisiblePart("where", "At $place"))
            related("session")?.let { add(VisiblePart("session", "Session · $it")) }
            if (entry.endTimestamp == null) entry.expectedEnd?.let {
                val planned = time(it)
                val format = if (planned.toLocalDate().toString() == entry.day(zone)) clock else short
                add(VisiblePart("planned", "Expected end · ${format.format(planned)}"))
            }
            for (field in entry.details) {
                val row = when {
                    field.url == null -> WorkflowyLabels.note(field.text.replace(Regex("[\\r\\n\\t]+"), " "), zone, ::escape, ::link)
                    field.key == "address" && field.url.startsWith("geo:") -> parts(plain(field.text), link(field.url, "Map"))
                    WorkflowyLabels.webHost(field.url) != null -> link(field.url, field.text.ifBlank { "Link" })
                    else -> plain(field.text)
                }
                if (row.isNotBlank()) add(VisiblePart("data/${field.key}", row, field.group))
            }
            val days = entry.days(zone).sorted()
            for ((i, day) in days.withIndex()) {
                val start = entry.timestamp?.let(::time)
                val end = entry.endTimestamp?.let(::time)
                val seconds = listOfNotNull(start, end).filter { it.toLocalDate().toString() == day }
                val precise = if (seconds.any { it.second != 0 || it.nano != 0 }) {
                    seconds.joinToString("–") { exact.format(it) }
                } else null
                val label = when {
                    days.size == 1 -> "View day"
                    i == 0 -> "Start day"
                    else -> "End day"
                }
                val target = link(WorkflowyLinkPolicy.deepLink(dayLinks.getValue(day)), label)
                add(VisiblePart("date/$i", parts(date(LocalDate.parse(day)), precise, target)))
            }
            add(VisiblePart("ph", appLink(scope, entry.ref)))
        }
        return VisibleEntry(title(entry, person, place), body)
    }
}
