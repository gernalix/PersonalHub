package com.gernalix.personalhub.workflowysync

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import org.json.JSONArray
import com.gernalix.personalhub.core.hubcontext.WorkflowyLinkPolicy

internal enum class SyncModule(val label: String, val tag: String) {
    PEOPLE("People", "people"), TIMER("Timer", "timer"), PLACES("Places", "places"),
    FINANCE("Finance", "finance"), SEX("Sex", "sex")
}

internal data class SyncEntry(
    val module: SyncModule, val kind: String, val id: String, val title: String,
    val timestamp: Long? = null, val details: List<String> = emptyList(),
    val tags: List<String> = emptyList(), val related: List<String> = emptyList(),
    val endTimestamp: Long? = null,
) {
    val key: String get() = "${module.tag}/$kind/$id"
    fun day(zone: ZoneId): String? = timestamp?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() }
    fun name(zone: ZoneId): String = buildString {
        timestamp?.let { append(Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm:ss"))); append(" · ") }
        append(title.replace(Regex("[\\r\\n\\t]+"), " ").trim().ifBlank { kind }.take(350))
        append(" #ph #"); append(module.tag)
        tags.map { it.trim().replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_') }
            .filter { it.isNotBlank() }.distinct().sorted().forEach { append(" #"); append(it.take(80)) }
    }
}

internal fun syncHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** Read-only projection of explicitly allowed PH data. No credentials, attachments, card numbers or raw DB exports. */
/** Explicit framing avoids collisions between, for example, one comma-containing field and two fields. */
internal fun projectionFingerprint(entries: List<SyncEntry>, since: LocalDate, zone: ZoneId): String {
    val records=JSONArray()
    for (entry in entries) records.put(JSONArray()
        .put(entry.key).put(entry.title).put(entry.timestamp ?: JSONObject.NULL)
        .put(entry.endTimestamp ?: JSONObject.NULL)
        .put(JSONArray(entry.details)).put(JSONArray(entry.tags)).put(JSONArray(entry.related)))
    // Rendering format is part of the fingerprint so upgrades reconcile unchanged V1 origins.
    return syncHash(JSONArray().put("workflowy-index-v2").put(since.toString()).put(zone.id).put(records).toString())
}

private typealias Row = Map<String, String?>

internal object WorkflowyProjection {
    fun snapshot(context: Context, since: LocalDate, zone: ZoneId): List<SyncEntry>? =
        DatabaseGate.accessIfOpen { read(PersonalHubDatabase.get(context).openHelper.readableDatabase, since, zone) }

    private fun SupportSQLiteDatabase.rows(sql: String, vararg args: Any?): List<Row> = query(sql, args).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.columnNames.mapIndexed { i, name -> name to if (cursor.isNull(i)) null else cursor.getString(i) }.toMap()) }
    }
    private fun Row.text(key: String) = get(key).orEmpty()
    private fun Row.time(key: String) = get(key)?.toLongOrNull()
    private fun Row.field(key: String, label: String = key): String? = text(key).takeIf { it.isNotBlank() }?.let { "$label: $it" }
    private fun Row.details(vararg keys: Pair<String, String>) = keys.mapNotNull { (key, label) -> field(key, label) }
    private fun phoneSafeField(row: Row): Boolean = !Regex("photo|image|video|audio|password|secret|token|credential|pin|attachment", RegexOption.IGNORE_CASE).containsMatchIn(row.text("field_type") + " " + row.text("custom_title"))
    private fun ref(module: SyncModule, kind: String, id: String?) = id?.takeIf { it.isNotBlank() }?.let { "${module.tag}/$kind/$it" }

    internal fun read(db: SupportSQLiteDatabase, since: LocalDate, zone: ZoneId): List<SyncEntry> {
        val cutoff = since.atStartOfDay(zone).toInstant().toEpochMilli()
        val peopleFields = db.rows("SELECT f.contact_id,f.field_type,f.value,d.title AS custom_title FROM contact_fields f LEFT JOIN contact_custom_field_definitions d ON d.id=f.custom_definition_id ORDER BY f.contact_id,f.position,f.id").groupBy { it.text("contact_id") }
        val people = db.rows("SELECT id,public_id,created_at,updated_at,archived_at FROM contacts WHERE deleted_at IS NULL")
        val names = people.associate { p -> p.text("public_id") to (peopleFields[p.text("id")].orEmpty().firstOrNull { it.text("field_type") == "name" }?.text("value")?.takeIf { it.isNotBlank() } ?: "Person") }
        val places = db.rows("SELECT uuid,nickname,address,lat,lon,radius_m,notes,created_at,updated_at,archived FROM places")
        val placeNames = places.associate { it.text("uuid") to it.text("nickname") }
        val sharedTags = db.rows("SELECT b.module_id,b.entity_kind,b.canonical_id,t.name FROM hub_tag_assignments a JOIN hub_entity_bindings b ON b.id=a.target_binding_id JOIN hub_tags t ON t.id=a.tag_id WHERE b.module_id IN ('people','timer','places','soldi','sex') AND t.archived=0")
            .groupBy { "${if (it.text("module_id") == "soldi") "finance" else it.text("module_id")}/${it.text("entity_kind")}/${it.text("canonical_id")}" }
            .mapValues { (_, rows) -> rows.map { it.text("name") }.distinct().sorted() }
        val personTags = db.rows("SELECT ct.contact_id,t.name FROM contact_tags ct JOIN tags t ON t.id=ct.tag_id").groupBy { it.text("contact_id") }
        val placeTags = db.rows("SELECT r.place_uuid,t.name FROM place_tag_cross_ref r JOIN place_tags t ON t.id=r.tag_id").groupBy { it.text("place_uuid") }
        val financeTags = db.rows("SELECT r.transactionId,t.name FROM finance_transaction_tags r JOIN finance_tags t ON t.id=r.tagId").groupBy { it.text("transactionId") }
        fun fmt(value: Long?): String? = value?.let { Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) }
        val timerTagNames = db.rows("SELECT json FROM snapshot WHERE id=1").firstOrNull()?.get("json")?.let { raw ->
            val tags=JSONObject(raw).optJSONArray("tags")
            if (tags == null) emptyMap() else (0 until tags.length()).associate { i ->
                val tag=tags.getJSONObject(i); tag.getLong("id").toString() to tag.getString("name")
            }
        }.orEmpty()
        val sessionTags = db.rows("SELECT st.session_id,st.tag_id FROM session_tags st JOIN sessions s ON s.id=st.session_id WHERE s.start_ms>=? AND s.deleted_at_ms IS NULL",cutoff).groupBy { it.text("session_id") }
        val quickTags = db.rows("SELECT qt.entry_id,qt.tag_id FROM quick_event_entry_tags qt JOIN quick_event_entries e ON e.id=qt.entry_id WHERE e.timestamp_ms>=? AND e.deleted_at_ms IS NULL",cutoff).groupBy { it.text("entry_id") }
        val result = buildList {
            for (p in people) {
                val id = p.text("public_id"); if (id.isBlank()) continue
                add(SyncEntry(SyncModule.PEOPLE,"person",id,names[id].orEmpty(), details = peopleFields[p.text("id")].orEmpty().filter(::phoneSafeField).mapNotNull { f -> f.field("value",f.text("custom_title").ifBlank { f.text("field_type") }) } + listOfNotNull(fmt(p.time("archived_at"))?.let { "Archived: $it" }), tags=personTags[p.text("id")].orEmpty().map { it.text("name") }))
            }
            for (r in db.rows("SELECT i.id,i.timestamp_utc,i.initiative_type,c.public_id FROM contact_initiatives i JOIN contacts c ON c.id=i.contact_id WHERE i.timestamp_utc>=? AND c.deleted_at IS NULL", cutoff)) {
                val id=r.text("public_id")
                add(SyncEntry(SyncModule.PEOPLE,"initiative",r.text("id"),"${r.text("initiative_type")} · ${names[id] ?: "Person"}",r.time("timestamp_utc"),related=listOfNotNull(ref(SyncModule.PEOPLE,"person",id))))
            }
            for (r in db.rows("SELECT id,canonical_id,title,start_ms,end_ms,expected_end_ms FROM sessions WHERE deleted_at_ms IS NULL AND start_ms>=?",cutoff)) {
                val tags=sessionTags[r.text("id")].orEmpty().mapNotNull { timerTagNames[it.text("tag_id")] }
                val title=r.text("title").ifBlank { tags.joinToString(", ").ifBlank { "Session" } }
                add(SyncEntry(SyncModule.TIMER,"session",r.text("canonical_id"),title,r.time("start_ms"),listOfNotNull(fmt(r.time("expected_end_ms"))?.let { "Expected end: $it" }),tags,endTimestamp=r.time("end_ms")))
            }
            val quickFields=db.rows("SELECT f.entry_id,f.label,f.value FROM quick_event_entry_field_values f JOIN quick_event_entries e ON e.id=f.entry_id WHERE e.timestamp_ms>=? AND e.deleted_at_ms IS NULL ORDER BY f.display_order,f.id",cutoff).groupBy { it.text("entry_id") }
            for (r in db.rows("SELECT id,canonical_id,title,timestamp_ms FROM quick_event_entries WHERE deleted_at_ms IS NULL AND timestamp_ms>=?",cutoff)) {
                add(SyncEntry(SyncModule.TIMER,"quick_event_entry",r.text("canonical_id"),r.text("title"),r.time("timestamp_ms"),quickFields[r.text("id")].orEmpty().mapNotNull { it.field("value",it.text("label")) },quickTags[r.text("id")].orEmpty().mapNotNull { timerTagNames[it.text("tag_id")] }))
            }
            for (r in places.filter { it.text("archived") == "0" }) {
                val id=r.text("uuid")
                add(SyncEntry(SyncModule.PLACES,"place",id,r.text("nickname"),details=r.details("address" to "Address","lat" to "Latitude","lon" to "Longitude","radius_m" to "Radius (m)","notes" to "Notes","archived" to "Archived"),tags=placeTags[id].orEmpty().map { it.text("name") }))
            }
            for (r in db.rows("SELECT event_uuid,place_id,event_type,timestamp,source,notes FROM place_events WHERE timestamp>=?",cutoff)) {
                val id=r.text("place_id")
                add(SyncEntry(SyncModule.PLACES,"visit",r.text("event_uuid"),"${r.text("event_type")} · ${placeNames[id] ?: "Place"}",r.time("timestamp"),r.details("source" to "Source","notes" to "Notes"),related=listOfNotNull(ref(SyncModule.PLACES,"place",id))))
            }
            val items=db.rows("SELECT l.transactionId,l.name,l.quantity,l.unitPrice FROM finance_line_items l JOIN finance_transactions t ON t.id=l.transactionId WHERE t.occurredAt>=? ORDER BY l.id",cutoff).groupBy { it.text("transactionId") }
            for (r in db.rows("SELECT t.id,t.uuid,t.amount,t.currency,t.occurredAt,t.notes,t.placeId,c.public_id,a.name AS account,ft.name AS title,fc.name AS chain FROM finance_transactions t LEFT JOIN contacts c ON c.id=t.personId LEFT JOIN finance_accounts a ON a.id=t.accountId LEFT JOIN finance_titles ft ON ft.id=t.titleId LEFT JOIN finance_chains fc ON fc.id=t.chainId WHERE t.occurredAt>=?",cutoff)) {
                val label=r.text("title").ifBlank { r.text("chain").ifBlank { "Transaction" } }
                add(SyncEntry(SyncModule.FINANCE,"transaction",r.text("uuid"),"${r.text("amount")} ${r.text("currency")} · $label",r.time("occurredAt"),r.details("account" to "Account","chain" to "Merchant","notes" to "Notes") + listOfNotNull(names[r.text("public_id")]?.let { "Person: $it" },placeNames[r.text("placeId")]?.let { "Place: $it" }) + items[r.text("id")].orEmpty().map { "Item: ${it.text("name")} × ${it.text("quantity")} (${it.text("unitPrice")})" },financeTags[r.text("id")].orEmpty().map { it.text("name") },listOfNotNull(ref(SyncModule.PEOPLE,"person",r["public_id"]),ref(SyncModule.PLACES,"place",r["placeId"]))))
            }
            for (r in db.rows("SELECT * FROM sex_encounters WHERE inizio>=?",cutoff)) {
                val ignored=setOf("id","inizio","fine","partner_id","luogo_id","timer_session_id","sesh_id","orgia_id","cruising_id","video","audio","created_at","updated_at","workflowy")
                add(SyncEntry(SyncModule.SEX,"encounter",r.text("id"),"Encounter · ${names[r.text("partner_id")] ?: "Partner"}",r.time("inizio"),listOfNotNull(placeNames[r.text("luogo_id")]?.let { "Place: $it" },WorkflowyLinkPolicy.normalize(r.text("workflowy"))?.let { "Existing Workflowy link: $it" }) + r.keys.filterNot(ignored::contains).sorted().mapNotNull { r.field(it) },related=listOfNotNull(ref(SyncModule.PEOPLE,"person",r["partner_id"]),ref(SyncModule.PLACES,"place",r["luogo_id"])),endTimestamp=r.time("fine")))
            }
        }
        return result.filter { it.id.isNotBlank() }.map { it.copy(tags=(it.tags + sharedTags[it.key].orEmpty()).distinct().sorted()) }
            .sortedWith(compareBy<SyncEntry> { it.module.ordinal }.thenBy { it.timestamp ?: Long.MIN_VALUE }.thenBy { it.key })
    }
}
