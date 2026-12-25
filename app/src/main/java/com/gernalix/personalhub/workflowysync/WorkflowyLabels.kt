package com.gernalix.personalhub.workflowysync

import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Clean generated display strings only. Never transform user-owned nodes, manual
 * note suffixes, storage keys or the destinations of live shortcuts. */
internal object WorkflowyLabels {
    private val identifiers = Regex(
        """(?i)(?:\b(?:uuid|id|hash|[a-z]+_id)\s*[:=]\s*)?(?:\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\b|\b[0-9a-f]{24,}\b|\b[a-z][a-z0-9+.-]*://\S+|\bPH_SYNC_\S+)""",
    )
    private val structural = Regex("""(?:^|\s)#(?:ph|ph_sync|ph_(?:people|places|timer|finance|sex))\b""", RegexOption.IGNORE_CASE)
    private val reference = Regex("""(?i)\b(?:uuid|(?:[a-z]+_)*id|hash|rowid|canonical_id)\s*[:=·]\s*[\w+./=-]+""")
    // Consume a whole URI before looking for another scheme inside its query.
    // Only webHost can authorize a visible web link.
    private val external = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s<>"']+""")
    private val iso = Regex("""\b\d{4}-\d{2}-\d{2}(?:T\d\d:\d\d(?::\d\d(?:\.\d+)?)?(?:Z|[+-]\d\d:\d\d)?)?\b""")
    private val json = Regex("""(?:^|·\s*)(?:\{\s*"|\[\s*[\[{"0-9])""")
    private val day = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH)
    private val time = DateTimeFormatter.ofPattern("d MMM uuuu HH:mm", Locale.ENGLISH)
    private val opaque = Regex("""(?:^|·\s*)[a-zA-Z0-9_+/=-]{48,}$""")

    fun text(raw: String, zone: ZoneId): String {
        if (json.containsMatchIn(raw) || opaque.containsMatchIn(raw)) return ""
        val reduced = external.replace(raw) { webHost(it.value) ?: "" }
        val value = structural.replace(identifiers.replace(reference.replace(reduced, ""), ""), "").trim()
        if (value.endsWith("·")) return ""
        return iso.replace(value) { match ->
            val literal = match.value
            runCatching {
                if ('T' !in literal) LocalDate.parse(literal).format(day)
                else runCatching { OffsetDateTime.parse(literal).atZoneSameInstant(zone).format(time) }
                    .getOrElse { LocalDateTime.parse(literal).format(time) }
            }.getOrDefault("")
        }.trim()
    }

    /** Keep a usable destination even when a note contains prose before or
     * after it. Invalid or credential-bearing URLs are never made clickable. */
    fun note(raw: String, zone: ZoneId, escape: (String) -> String, link: (String, String) -> String): String {
        if (!external.containsMatchIn(raw)) return escape(text(raw, zone))
        if (json.containsMatchIn(raw) || opaque.containsMatchIn(raw)) return ""
        val result = mutableListOf<String>()
        var index = 0
        for (match in external.findAll(raw)) {
            val before = raw.substring(index, match.range.first).trimEnd()
            val prefix = before.endsWith("·")
            val prose = escape(text(before.removeSuffix("·"), zone))
            val url = match.value.trimEnd('.', ',', '!', ';')
            val host = webHost(url)?.let { text(it, zone) }?.takeIf { it.isNotBlank() }
            if (prose.isNotBlank() && (!prefix || host != null)) result.add(if (prefix) "$prose ·" else prose)
            if (host != null) result.add(link(url, if (host == "workflowy.com") "Linked note" else host))
            index = match.range.last + 1
        }
        val last = escape(text(raw.substring(index), zone))
        if (last.isNotBlank()) result.add(last)
        return result.joinToString(" ")
    }

    /** Existing web destinations get short, readable labels. Never turn arbitrary
     * user text or a non-web scheme into an executable link. */
    fun webHost(value: String): String? = runCatching {
        val uri = URI(value)
        uri.host?.takeIf {
            uri.scheme?.lowercase(Locale.ROOT) in setOf("https", "http") && uri.userInfo == null
        }?.removePrefix("www.")
    }.getOrNull()
}
