package com.gernalix.personalhub.shipments

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate

internal class ShipmentStore(private val context: Context) {
    fun read(): ShipmentsState = DatabaseGate.access { read(db()) }

    /** Runs the full read–validate–write under the profile/database replacement gate. */
    fun update(profile: String, change: (ShipmentsState) -> ShipmentsState): ShipmentsState = DatabaseGate.access {
        require(DatabaseProfiles.activeProfileId(context) == profile) { "The active profile has changed" }
        val db = db()
        val before = read(db)
        val after = change(before)
        if (before != after) {
            val raw = after.encode().toString()
            require(raw.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "The shipment archive is full" }
            db.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)", arrayOf(NAMESPACE, raw))
        }
        after
    }

    fun recordReminderAttempt(profile: String, key: String) = DatabaseGate.access {
        check(!db().inTransaction()) { "A reminder attempt must commit before posting" }
        update(profile) { it.copy(attemptedReminders = it.attemptedReminders + key) }
    }

    fun places(): List<Choice> = DatabaseGate.access {
        db().query("SELECT uuid, nickname, address FROM places WHERE archived=0 ORDER BY nickname COLLATE NOCASE").use {
            buildList {
                while (it.moveToNext()) add(Choice(it.getString(0), listOfNotNull(it.getString(1), it.getString(2))
                    .filter(String::isNotBlank).joinToString(" · ").ifBlank { "Unnamed Place" }))
            }
        }
    }

    fun financeChoices(query: String, order: ShipmentOrder?): ShipmentCatalog = DatabaseGate.access {
        val db = db()
        val paymentIds = order?.payments.orEmpty().toList()
        val productIds = order?.products.orEmpty().toList()
        fun selection(column: String, ids: List<String>) =
            if (ids.isEmpty()) "0=1" else "$column IN (${ids.joinToString(",") { "?" }})"
        val filter = """
            ? = '' OR instr(lower(coalesce(n.name,'') || ' ' || coalesce(t.notes,'') || ' ' ||
                t.amount || ' ' || t.currency), lower(?)) > 0
        """.trimIndent()
        val payments = db.query("""
            SELECT t.uuid, coalesce(n.name, ''), t.amount, t.currency, t.occurredAt, coalesce(t.notes, '')
            FROM finance_transactions t LEFT JOIN finance_titles n ON n.id=t.titleId
            WHERE ${selection("t.uuid", paymentIds)} OR $filter
            ORDER BY (${selection("t.uuid", paymentIds)}) DESC, t.occurredAt DESC LIMIT 200
        """.trimIndent(), (paymentIds + listOf(query, query) + paymentIds).toTypedArray()).use {
            buildList {
                while (it.moveToNext()) {
                    val date = Instant.ofEpochMilli(it.getLong(4)).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                    val title = it.getString(1).ifBlank { it.getString(5).lineSequence().first().take(80).ifBlank { "Transaction" } }
                    add(Choice(it.getString(0), "$title · ${it.getString(2)} ${it.getString(3)} · ${date.displayDate()}"))
                }
            }
        }
        val products = db.query("""
            SELECT p.uuid, p.name, t.uuid FROM finance_line_items p
            JOIN finance_transactions t ON t.id=p.transactionId
            LEFT JOIN finance_titles n ON n.id=t.titleId
            WHERE ${selection("p.uuid", productIds)} OR instr(lower(p.name), lower(?)) > 0 OR $filter
            ORDER BY (${selection("p.uuid", productIds)}) DESC, t.occurredAt DESC, p.name COLLATE NOCASE LIMIT 300
        """.trimIndent(), (productIds + listOf(query, query, query) + productIds).toTypedArray()).use {
            buildList { while (it.moveToNext()) add(Choice(it.getString(0), it.getString(1), it.getString(2))) }
        }
        ShipmentCatalog(payments, products)
    }

    fun ordersForTransaction(uuid: String): List<ShipmentOrder> = DatabaseGate.access {
        val products = db().query("""
            SELECT p.uuid FROM finance_line_items p JOIN finance_transactions t ON t.id=p.transactionId WHERE t.uuid=?
        """.trimIndent(), arrayOf(uuid)).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        read().orders.filter { uuid in it.payments || it.products.any(products::contains) }
    }

    fun placeExists(id: String): Boolean = DatabaseGate.access {
        db().query("SELECT 1 FROM places WHERE uuid=? AND archived=0", arrayOf(id)).use { it.moveToFirst() }
    }

    fun linkExists(table: String, id: String): Boolean = DatabaseGate.access {
        require(table in setOf("finance_transactions", "finance_line_items"))
        db().query("SELECT 1 FROM $table WHERE uuid=?", arrayOf(id)).use { it.moveToFirst() }
    }

    private fun db() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    private fun read(db: SupportSQLiteDatabase): ShipmentsState =
        db.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(NAMESPACE)).use {
            if (it.moveToFirst()) decodeState(JSONObject(it.getString(0))) else ShipmentsState()
        }

    private companion object { const val NAMESPACE = "shipments.v1" }
}

internal data class Choice(val id: String, val label: String, val parent: String? = null)
internal data class ShipmentCatalog(
    val payments: List<Choice> = emptyList(),
    val products: List<Choice> = emptyList(),
)

internal fun LocalDate.displayDate(): String = format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu"))

private fun ShipmentsState.encode() = JSONObject()
    .put("format", 1)
    .put("shipments", JSONArray(shipments.map { row ->
        JSONObject().put("id", row.id).put("title", row.title).put("carrier", row.carrier.name)
            .put("tracking", JSONArray(row.tracking.sorted())).put("status", row.status?.name)
            .put("statusEventId", row.statusEventId).put("etaEventId", row.etaEventId).put("deadlineEventId", row.deadlineEventId)
            .put("orderId", row.orderId).put("placeId", row.placeId).put("shop", row.shop)
            .put("pickupCode", row.pickupCode).put("link", row.link).put("eta", row.eta?.toString())
            .put("deadline", row.deadline?.toString()).put("notes", row.notes)
            .put("reminders", row.reminders).put("manualFields", JSONArray(row.manualFields.sorted()))
            .put("events", JSONArray(row.events.map { event ->
                JSONObject().put("id", event.id).put("date", event.date.toString()).put("status", event.status?.name)
                    .put("note", event.note).put("source", event.source).put("signature", event.signature)
                    .put("messageKeys", JSONArray(event.messageKeys.sorted()))
                    .put("eta", event.eta?.toString()).put("deadline", event.deadline?.toString())
            }))
    }))
    .put("orders", JSONArray(orders.map { order ->
        JSONObject().put("id", order.id).put("title", order.title).put("reference", order.reference)
            .put("sender", order.sender).put("payments", JSONArray(order.payments.sorted())).put("products", JSONArray(order.products.sorted()))
    }))
    .put("packs", JSONArray(packs.map(ParserPack::encode)))
    .put("unavailable", JSONArray(unavailable.sorted()))
    .put("deletedTracking", JSONArray(deletedTracking.sorted()))
    .put("notified", JSONArray(notified.sorted()))
    .put("attemptedReminders", JSONArray(attemptedReminders.sorted()))

private fun decodeState(root: JSONObject): ShipmentsState {
    require(root.getInt("format") == 1) { "Unknown shipment archive format" }
    return ShipmentsState(
        shipments = root.records("shipments") { row ->
            Shipment(id = row.getString("id"), title = row.getString("title"), carrier = Carrier.valueOf(row.getString("carrier")),
                tracking = row.strings("tracking"), status = row.string("status")?.let(ShipmentStatus::valueOf),
                statusEventId = row.string("statusEventId"), etaEventId = row.string("etaEventId"),
                deadlineEventId = row.string("deadlineEventId"), orderId = row.string("orderId"), placeId = row.string("placeId"), shop = row.getString("shop"),
                pickupCode = row.getString("pickupCode"), link = row.getString("link"),
                eta = row.string("eta")?.let(LocalDate::parse), deadline = row.string("deadline")?.let(LocalDate::parse),
                notes = row.getString("notes"), reminders = row.getBoolean("reminders"), manualFields = row.strings("manualFields"),
                events = row.records("events") { event ->
                    ShipmentEvent(event.getString("id"), Instant.parse(event.getString("date")),
                        event.string("status")?.let(ShipmentStatus::valueOf), event.getString("note"), event.string("source"),
                        event.strings("messageKeys"), event.string("signature"),
                        event.string("eta")?.let(LocalDate::parse), event.string("deadline")?.let(LocalDate::parse))
                })
        },
        orders = root.records("orders") { order ->
            ShipmentOrder(order.getString("id"), order.getString("title"), order.getString("reference"),
                order.string("sender"), order.strings("payments"), order.strings("products"))
        },
        packs = root.records("packs", ::decodePack),
        unavailable = root.strings("unavailable"), deletedTracking = root.strings("deletedTracking"), notified = root.strings("notified"),
        attemptedReminders = if (root.has("attemptedReminders")) root.strings("attemptedReminders") else emptySet(),
    )
}

private fun JSONObject.string(key: String): String? = if (isNull(key)) null else getString(key)
private fun JSONObject.strings(key: String): Set<String> = getJSONArray(key).let { rows ->
    List(rows.length(), rows::getString).toSet()
}
private fun <T> JSONObject.records(key: String, decode: (JSONObject) -> T): List<T> = getJSONArray(key).let { rows ->
    List(rows.length()) { decode(rows.getJSONObject(it)) }
}
