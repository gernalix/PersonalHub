package com.gernalix.personalhub.workflowysync

import android.content.Context
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.WorkflowyLinkPolicy
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal enum class SyncModule(val label: String, val tag: String) {
    PEOPLE("People", "people"), TIMER("Timer", "timer"), PLACES("Places", "places"),
    FINANCE("Finance", "finance"), SEX("Sex", "sex");

    val host get() = when (this) { FINANCE -> "soldi"; SEX -> "sesso"; else -> tag }
}

/** Identity of a field is independent of its text and its position among siblings. */
internal data class SyncField(
    val key: String, val text: String, val group: String? = null, val url: String? = null,
)

internal data class SyncEntry(
    val module: SyncModule, val kind: String, val id: String, val title: String,
    val timestamp: Long? = null, val details: List<SyncField> = emptyList(),
    val tags: List<String> = emptyList(), val related: List<String> = emptyList(),
    val endTimestamp: Long? = null, val expectedEnd: Long? = null,
) {
    val key: String get() = "${module.tag}/$kind/$id"
    val ref get() = HubEntityRef(module.host, kind, id)
    fun day(zone: ZoneId): String? = timestamp?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() }
    fun days(zone: ZoneId): Set<String> = setOfNotNull(day(zone), endTimestamp?.takeIf { end ->
        timestamp != null && end >= timestamp
    }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() })
}

internal fun syncHash(value: String): String {
    val digits = "0123456789abcdef"
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return buildString(64) {
        for (byte in bytes) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }
}

/** Explicit framing avoids collisions between, for example, one comma-containing field and two fields. */
internal fun projectionFingerprint(entries: List<SyncEntry>, since: LocalDate, zone: ZoneId): String {
    val records = JSONArray()
    for (entry in entries) records.put(JSONArray()
        .put(entry.key).put(entry.title).put(entry.timestamp ?: JSONObject.NULL)
        .put(entry.endTimestamp ?: JSONObject.NULL).put(entry.expectedEnd ?: JSONObject.NULL)
        .put(JSONArray(entry.details.map { JSONArray(listOf(it.key, it.text, it.group, it.url)) }))
        .put(JSONArray(entry.tags)).put(JSONArray(entry.related)))
    return syncHash(JSONArray().put("workflowy-navigation-2").put(since.toString()).put(zone.id).put(records).toString())
}

private typealias Row = Map<String, String?>

/** Read-only projection. Keep the five-module boundary and explicitly select permitted fields. */
internal object WorkflowyProjection {
    fun snapshot(context: Context, since: LocalDate, zone: ZoneId): List<SyncEntry>? =
        DatabaseGate.accessIfOpen { read(PersonalHubDatabase.get(context).openHelper.readableDatabase, since, zone) }

    private fun SupportSQLiteDatabase.rows(sql: String, vararg args: Any?): List<Row> = query(sql, args).use { cursor ->
        val names = cursor.columnNames
        buildList {
            while (cursor.moveToNext()) add(names.mapIndexed { i, name ->
                name to if (cursor.isNull(i)) null else cursor.getString(i)
            }.toMap())
        }
    }
    private fun Row.text(key: String) = get(key).orEmpty().trim()
    private fun Row.time(key: String) = get(key)?.toLongOrNull()
    private fun Row.field(key: String, label: String = "") = text(key).takeIf(String::isNotBlank)?.let {
        SyncField(key, if (label.isBlank()) it else "$label · $it")
    }
    private val privateField = Regex(
        "photo|image|video|audio|password|secret|token|credential|pin|attachment|passcode|card.number|private.key",
        RegexOption.IGNORE_CASE,
    )
    private fun ref(module: SyncModule, kind: String, id: String?) =
        id?.takeIf(String::isNotBlank)?.let { "${module.tag}/$kind/$it" }

    private fun Row.linkedPlace() = text("field_type") == "address" && text("source") == "luoghi"

    // Only the exact navigation form published by PeopleHubAdapter identifies a contact.
    private fun Row.linkedPerson(owner: String): String? {
        val standard = this["custom_definition_id"] == null && text("field_type") in setOf("u", "url", "link")
        if ((!standard && text("custom_link") != "1") || privateField.containsMatchIn(text("custom_title"))) return null
        val value = text("value")
        val prefix = "supercontacts://contact/"
        if (!value.startsWith(prefix)) return null
        val id = Uri.decode(value.removePrefix(prefix)).orEmpty()
        if (id.isBlank() || id == owner || value != prefix + Uri.encode(id)) return null
        return ref(SyncModule.PEOPLE, "person", id)
    }

    private fun personFields(fields: List<Row>, name: String, zone: ZoneId): List<SyncField> = fields.mapNotNull { f ->
        val type = f.text("field_type")
        val custom = f.text("custom_title")
        val value = f.text("value")
        if (privateField.containsMatchIn("$type $custom") || value.isBlank() || value == name || f.linkedPlace() ||
            type in setOf("tag", "facebook_user_id") || type in setOf("first_name","last_name") && name.contains(value)
        ) return@mapNotNull null
        val key = "field/${f.text("id")}"
        val host = WorkflowyLabels.webHost(value)
        if (host != null) {
            val label = WorkflowyLabels.text(custom, zone).ifBlank {
                if (WorkflowyLinkPolicy.normalize(value) != null) "Linked note" else WorkflowyLabels.text(host, zone)
            }
            return@mapNotNull SyncField(key, label, "Contact details", value)
        }
        val visible = WorkflowyLabels.text(value, zone).ifBlank { return@mapNotNull null }
        val label = custom.ifBlank {
            when (type.lowercase(Locale.ROOT)) {
                "phone", "mobile", "email", "address", "website" -> ""
                "name" -> "Also known as"
                "birthday", "birth_date", "date_of_birth" -> "Birthday"
                "age" -> if (value.toIntOrNull() == null) "Birthday" else "Age"
                "instagram_username" -> "Instagram"
                "grindr_nick" -> "Grindr"
                "address_2" -> "Other address"
                else -> type.replace('_', ' ').lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
            }
        }
        val content = if (value.contains("https://", true) || value.contains("http://", true)) value else visible
        SyncField(key, if (label.isBlank()) content else "$label · $content",
            if (type == "note") null else "Contact details")
    }.distinctBy { it.text to it.url }

    private fun placeFields(r: Row) = buildList {
        val lat = r.text("lat").toDoubleOrNull()?.takeIf { it in -90.0..90.0 }
        val lon = r.text("lon").toDoubleOrNull()?.takeIf { it in -180.0..180.0 }
        val map = if (lat != null && lon != null) "geo:$lat,$lon" else null
        val address = r.text("address").takeUnless { r.text("nickname").isBlank() || it == r.text("nickname") }.orEmpty()
        if (map != null || address.isNotBlank()) add(SyncField("address", address, url = map))
        r.text("radius_m").toBigDecimalOrNull()?.takeIf { it.signum() > 0 }?.let {
            add(SyncField("radius", "Geofence · ${it.stripTrailingZeros().toPlainString()} m"))
        }
        r.field("notes", "Notes")?.let(::add)
    }

    // Only answers that the previous projection already exported. Never select media, new columns or legacy IDs.
    private val answers = linkedMapOf(
        "anale" to "Anal", "orale" to "Oral", "masturbazione" to "Manual", "gruppo" to "Group",
        "cruising" to "Cruising", "sostanze" to "Substances", "eiaculazione" to "Ejaculation",
        "droghe_offerte" to "Substances offered", "overdose" to "Overdose", "mia_iniz" to "My initiative",
        "gli_piacque" to "Partner enjoyed it", "lui_succhia" to "Received oral", "io_scopo" to "Topped",
        "io_succhio" to "Gave oral", "lui_scopa" to "Partner topped", "bb" to "Condomless",
        "record" to "Recording", "lube" to "Lubricant", "libido" to "Libido", "dom" to "Dominant",
        "dolore" to "Pain", "chiacchiere" to "Conversation", "kink" to "Kink", "viene_sega" to "Manual ejaculation",
    )
    private fun encounterFields(r: Row) = buildList {
        WorkflowyLinkPolicy.normalize(r.text("workflowy"))?.let { add(SyncField("link", "Linked note", url = it)) }
        for ((value, prefix) in listOf("1" to "", "0" to "No · ")) {
            val labels = answers.filterKeys { r[it] == value }.values
            if (labels.isNotEmpty()) add(SyncField("answers/$value", prefix + labels.joinToString(", "), "Details"))
        }
        r.field("voto", "Rating")?.let { add(it.copy(group = "Details")) }
        r.field("dove_sborra", "Ejaculation location")?.let { add(it.copy(group = "Details")) }
        r.field("notes", "Notes")?.let(::add)
    }

    private fun financeFields(r: Row, items: List<Row>, label: String) = buildList {
        r.field("account")?.let(::add)
        if (label != r.text("chain")) r.field("chain", "Merchant")?.let(::add)
        for (item in items) {
            val amount = item.text("unitPrice").toBigDecimalOrNull()
            val quantity = item.text("quantity").toBigDecimalOrNull()
            val total = if (amount != null && quantity != null) {
                " · " + money(quantity.multiply(amount), r.text("currency"), signed = false)
            } else ""
            val count = quantity?.stripTrailingZeros()?.toPlainString()?.replace('.', ',')?.let { "$it × " }.orEmpty()
            add(SyncField("item/${item.text("uuid").ifBlank { item.text("id") }}",
                count + item.text("name").ifBlank { "Item" } + total, "Items"))
        }
        r.field("notes", "Notes")?.let(::add)
    }

    internal fun read(db: SupportSQLiteDatabase, since: LocalDate, zone: ZoneId): List<SyncEntry> {
        val cutoff = since.atStartOfDay(zone).toInstant().toEpochMilli()
        val peopleFields = db.rows("""
            SELECT f.id,f.contact_id,f.field_type,f.source,f.value,f.custom_definition_id,d.title AS custom_title,
                CASE WHEN d.kind='LINK' AND f.field_type=d.id
                    AND (d.owner_contact_id IS NULL OR d.owner_contact_id=f.contact_id) THEN 1 ELSE 0 END AS custom_link
            FROM contact_fields f
            JOIN contacts c ON c.id=f.contact_id AND c.deleted_at IS NULL
            LEFT JOIN contact_custom_field_definitions d ON d.id=f.custom_definition_id
            ORDER BY f.contact_id,f.position,f.id
        """.trimIndent()).groupBy { it.text("contact_id") }
        val people = db.rows("SELECT id,public_id,archived_at FROM contacts WHERE deleted_at IS NULL")
        val places = db.rows("SELECT uuid,nickname,address,lat,lon,radius_m,notes FROM places WHERE archived=0")
        val sharedTags = db.rows("""
            SELECT b.module_id,b.entity_kind,b.canonical_id,t.name FROM hub_tag_assignments a
            JOIN hub_entity_bindings b ON b.id=a.target_binding_id JOIN hub_tags t ON t.id=a.tag_id
            WHERE b.module_id IN ('people','timer','places','soldi','sex','sesso') AND t.archived=0
        """.trimIndent()).groupBy {
            val module = when (val host = it.text("module_id")) {
                "soldi" -> "finance"
                "sesso" -> "sex"
                else -> host
            }
            "$module/${it.text("entity_kind")}/${it.text("canonical_id")}"
        }
        val personTags = db.rows("SELECT ct.contact_id,t.name FROM contact_tags ct JOIN tags t ON t.id=ct.tag_id").groupBy { it.text("contact_id") }
        val placeTags = db.rows("SELECT r.place_uuid,t.name FROM place_tag_cross_ref r JOIN place_tags t ON t.id=r.tag_id").groupBy { it.text("place_uuid") }
        val financeTags = db.rows("SELECT r.transactionId,t.name FROM finance_transaction_tags r JOIN finance_tags t ON t.id=r.tagId").groupBy { it.text("transactionId") }
        val timerTagNames = db.rows("SELECT json FROM snapshot WHERE id=1").firstOrNull()?.get("json")?.let { raw ->
            val tags = JSONObject(raw).optJSONArray("tags")
            if (tags == null) emptyMap() else (0 until tags.length()).associate { i ->
                val tag = tags.getJSONObject(i)
                tag.getLong("id").toString() to tag.getString("name")
            }
        }.orEmpty()
        val sessionTags = db.rows("SELECT st.session_id,st.tag_id FROM session_tags st JOIN sessions s ON s.id=st.session_id WHERE s.start_ms>=? AND s.deleted_at_ms IS NULL",cutoff).groupBy { it.text("session_id") }
        val quickTags = db.rows("SELECT qt.entry_id,qt.tag_id FROM quick_event_entry_tags qt JOIN quick_event_entries e ON e.id=qt.entry_id WHERE e.timestamp_ms>=? AND e.deleted_at_ms IS NULL",cutoff).groupBy { it.text("entry_id") }
        val result = buildList {
            for (p in people) {
                val id = p.text("public_id")
                if (id.isBlank()) continue
                val fields = peopleFields[p.text("id")].orEmpty()
                val name = fields.firstOrNull { it.text("field_type") == "name" && it.text("value").isNotBlank() }
                    ?.text("value") ?: fields.filter { it.text("field_type") in setOf("first_name","last_name") }
                    .joinToString(" ") { it.text("value") }.ifBlank { "Person" }
                val archived = p.time("archived_at")?.let {
                    val date = Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH))
                    SyncField("archived", "Archived · $date")
                }
                add(SyncEntry(SyncModule.PEOPLE, "person", id, name,
                    details = personFields(fields, name, zone) + listOfNotNull(archived),
                    tags = personTags[p.text("id")].orEmpty().map { it.text("name") },
                    related = fields.mapNotNull { field ->
                        if (field.linkedPlace()) ref(SyncModule.PLACES, "place", field["value"]) else field.linkedPerson(id)
                    }))
            }
            for (r in db.rows("SELECT i.id,i.timestamp_utc,i.initiative_type,c.public_id FROM contact_initiatives i JOIN contacts c ON c.id=i.contact_id WHERE i.timestamp_utc>=? AND c.deleted_at IS NULL", cutoff)) {
                add(SyncEntry(SyncModule.PEOPLE, "initiative", r.text("id"), r.text("initiative_type"),
                    r.time("timestamp_utc"), related = listOfNotNull(ref(SyncModule.PEOPLE, "person", r["public_id"]))))
            }
            for (r in db.rows("SELECT id,canonical_id,title,start_ms,end_ms,expected_end_ms FROM sessions WHERE deleted_at_ms IS NULL AND start_ms>=?",cutoff)) {
                add(SyncEntry(SyncModule.TIMER, "session", r.text("canonical_id"), r.text("title").ifBlank { "Session" },
                    r.time("start_ms"), tags = sessionTags[r.text("id")].orEmpty().mapNotNull { timerTagNames[it.text("tag_id")] },
                    endTimestamp = r.time("end_ms"), expectedEnd = r.time("expected_end_ms")))
            }
            val quickFields = db.rows("SELECT f.id,f.entry_id,f.label,f.value FROM quick_event_entry_field_values f JOIN quick_event_entries e ON e.id=f.entry_id WHERE e.timestamp_ms>=? AND e.deleted_at_ms IS NULL ORDER BY f.display_order,f.id",cutoff).groupBy { it.text("entry_id") }
            for (r in db.rows("SELECT id,canonical_id,title,timestamp_ms FROM quick_event_entries WHERE deleted_at_ms IS NULL AND timestamp_ms>=?",cutoff)) {
                add(SyncEntry(SyncModule.TIMER, "quick_event_entry", r.text("canonical_id"), r.text("title").ifBlank { "Quick event" },
                    r.time("timestamp_ms"), quickFields[r.text("id")].orEmpty().mapNotNull { f ->
                        f.field("value", f.text("label"))?.copy(key = "field/${f.text("id")}")
                    }, quickTags[r.text("id")].orEmpty().mapNotNull { timerTagNames[it.text("tag_id")] }))
            }
            for (r in places) {
                val id = r.text("uuid")
                add(SyncEntry(SyncModule.PLACES, "place", id, r.text("nickname").ifBlank { r.text("address").ifBlank { "Place" } },
                    details = placeFields(r), tags = placeTags[id].orEmpty().map { it.text("name") }))
            }
            val visits = db.rows("""
                SELECT e.event_uuid,e.session_uuid,e.place_id,e.event_type,e.timestamp,e.notes
                FROM place_events e JOIN places p ON p.uuid=e.place_id AND p.archived=0
                WHERE e.timestamp>=? ORDER BY e.timestamp,e.event_uuid
            """.trimIndent(), cutoff)
            val stays = visits.groupBy { it.text("session_uuid") }
            for (r in visits) {
                val pair = stays[r.text("session_uuid")].orEmpty()
                val duration = if (r.text("session_uuid").isNotEmpty() && pair.size == 2 && r === pair.last() &&
                    pair[0]["place_id"] == r["place_id"] && pair[0]["event_type"] == "CHECK_IN" && r["event_type"] == "CHECK_OUT"
                ) elapsed(pair[0].time("timestamp"), r.time("timestamp")) else null
                add(SyncEntry(SyncModule.PLACES, "visit", r.text("event_uuid"), r.text("event_type"), r.time("timestamp"),
                    listOfNotNull(duration?.let { SyncField("stay", "Stay · $it") }, r.field("notes", "Notes")),
                    related = listOfNotNull(ref(SyncModule.PLACES, "place", r["place_id"]))))
            }
            val items = db.rows("SELECT l.id,l.uuid,l.transactionId,l.name,l.quantity,l.unitPrice FROM finance_line_items l JOIN finance_transactions t ON t.id=l.transactionId WHERE t.occurredAt>=? ORDER BY l.id",cutoff).groupBy { it.text("transactionId") }
            for (r in db.rows("""
                SELECT t.id,t.uuid,t.amount,t.currency,t.occurredAt,t.notes,t.placeId,
                COALESCE(NULLIF(t.person_canonical_id,''),c.public_id) AS person,
                a.name AS account,ft.name AS title,fc.name AS chain FROM finance_transactions t
                LEFT JOIN contacts c ON c.id=t.personId AND c.deleted_at IS NULL
                LEFT JOIN finance_accounts a ON a.id=t.accountId LEFT JOIN finance_titles ft ON ft.id=t.titleId
                LEFT JOIN finance_chains fc ON fc.id=t.chainId WHERE t.occurredAt>=?
            """.trimIndent(), cutoff)) {
                val label = r.text("title").ifBlank { r.text("chain").ifBlank { "Transaction" } }
                val amount = r.text("amount").toBigDecimalOrNull()?.let { money(it, r.text("currency")) + " · " }.orEmpty()
                add(SyncEntry(SyncModule.FINANCE, "transaction", r.text("uuid"), amount + label, r.time("occurredAt"),
                    financeFields(r, items[r.text("id")].orEmpty(), label),
                    financeTags[r.text("id")].orEmpty().map { it.text("name") },
                    listOfNotNull(ref(SyncModule.PEOPLE, "person", r["person"]), ref(SyncModule.PLACES, "place", r["placeId"]))))
            }
            val columns = answers.keys.joinToString(",")
            for (r in db.rows("SELECT id,inizio,fine,partner_id,luogo_id,timer_session_id,workflowy,notes,voto,dove_sborra,$columns FROM sex_encounters WHERE inizio>=?",cutoff)) {
                add(SyncEntry(SyncModule.SEX, "encounter", r.text("id"), "Encounter", r.time("inizio"),
                    encounterFields(r), related = listOfNotNull(ref(SyncModule.PEOPLE, "person", r["partner_id"]),
                        ref(SyncModule.PLACES, "place", r["luogo_id"]), ref(SyncModule.TIMER, "session", r["timer_session_id"])),
                    endTimestamp = r.time("fine")))
            }
        }
        val present = result.mapTo(hashSetOf()) { it.key }
        return result.filter { it.id.isNotBlank() }.map { entry ->
            entry.copy(title = WorkflowyLabels.text(entry.title, zone).ifBlank {
                when (entry.kind) { "person" -> "Person"; "place" -> "Place"; else -> "Entry" }
            }, tags = (entry.tags + sharedTags[entry.key].orEmpty().map { it.text("name") })
                .map { WorkflowyLabels.text(it, zone) }.filter { it.isNotBlank() && it.lowercase(Locale.ROOT) != "ph" }
                .distinct().sorted(),
                related = entry.related.filter { it in present }.distinct())
        }.sortedWith(compareBy<SyncEntry> { it.module.ordinal }.thenBy { it.timestamp ?: Long.MIN_VALUE }.thenBy { it.key })
    }
}
