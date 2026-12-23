package com.gernalix.personalhub

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.gernalix.luoghi.hub.PlacesHubAdapter
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.*
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.notifications.api.NotificationsHistory
import com.gernalix.sostanze.data.*
import com.supercontacts.app.hub.PeopleHubAdapter
import java.io.File
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic data only. Require a dedicated numbered package on the controlled emulator. */
internal class LinkedValuesFixtures(private val context: Context) {
    init {
        check(context.packageName.matches(Regex("""com\.gernalix\.personalhub\.qa119[0-9]+""")))
        check(Build.MODEL.contains("sdk", true) && Build.HARDWARE in setOf("goldfish", "ranchu"))
        check(DatabaseStartupGate.status(context).ready)
    }

    private val marker = context.getSharedPreferences("synthetic-linked-values", Context.MODE_PRIVATE)
    val db = PersonalHubDatabase.get(context)
    val sql = db.openHelper.writableDatabase
    private val now = System.currentTimeMillis() - 60_000
    private val earlier = now - 95L * 86400_000
    val person get() = checkNotNull(marker.getString("person", null))
    val place get() = checkNotNull(marker.getString("place", null))
    private val bank = "a".repeat(24)
    private fun bankKey(i: Int) = (100 + i).toString().padStart(24, '0')
    private fun uuid() = UUID.randomUUID().toString()

    suspend fun seed() {
        if (marker.getBoolean("complete", false)) return
        check(!marker.contains("started"))
        check(sql.query("SELECT 1 FROM contacts UNION ALL SELECT 1 FROM finance_transactions LIMIT 1").use { !it.moveToFirst() })
        check(marker.edit().putBoolean("started", true).commit())
        val people = PeopleHubAdapter(context)
        val places = PlacesHubAdapter(context)
        val ids = CanonicalIdentityCapsule(context)
        val first = requireNotNull(people.create(HubCreateRequest("Aster Reed"))).ref
        val second = requireNotNull(people.create(HubCreateRequest("Erin Park"))).ref
        val homonym = requireNotNull(people.create(HubCreateRequest("Aster Reed"))).ref
        val dock = requireNotNull(places.create(HubCreateRequest("North Dock"))).ref
        val station = requireNotNull(places.create(HubCreateRequest("Glass Hall"))).ref
        val company = "Orchid Laboratory for Sustainable Cities and Public Transportation"
        listOf(first to dock, second to station).forEachIndexed { index, (owner, location) ->
            sql.execSQL("UPDATE places SET address=? WHERE uuid=?",
                arrayOf<Any?>("Harbour Road ${17 + index}, 1000 Copenhagen, Denmark", location.canonicalId))
            listOf("company" to company, "address" to location.canonicalId, "nationality" to "Denmark").forEachIndexed { i, (type, text) ->
                sql.execSQL("""INSERT INTO contact_fields(contact_id,field_type,value,added_at,position,is_primary,source)
                    SELECT id,?,?,?,?,1,? FROM contacts WHERE public_id=?""",
                    arrayOf<Any?>(type, text, now, i + 1, if (type == "address") "luoghi" else "manual", owner.canonicalId))
            }
        }
        val timer = DefaultSessionCore(context)
        val account = FinanceAccount("fixture-daily", "Daily", "EUR")
        val dao = db.financeDao()
        dao.add(account)
        val merchant = dao.add(FinanceTitle(name = "Harbour Market"))
        val product = dao.add(FinanceProduct(name = "Oat bar"))
        val juice = dao.add(FinanceProduct(name = "Orange juice"))
        val tagger = HubContextRuntime.tags()
        val tag = requireNotNull(tagger.create(HubTagNamespaces.SOLDI, "weekend").tag)
        val category = requireNotNull(tagger.create(HubTagNamespaces.SOLDI_CATEGORY, "Groceries", kind = HubTagKinds.CATEGORY).tag)
        val personId = requireNotNull(db.contactsDao().getContactByPublicId(first.canonicalId)).contact.id
        val med = db.dao().insertSubstance(SubstanceEntity(name = "Vitamin QA", canonicalName = "vitamin qa",
            type = SubstanceTypes.INTEGRATORE, stockCurrent = 10.0, stockUnit = "mg", dosePerIntake = 1.0,
            doseUnit = "mg", dailyFrequency = 1, startEpochDay = 20_000, prn = true))
        val medId = ids.canonicalId("substances", med)
        val order = uuid()
        val parcels = JSONArray()
        val payments = JSONArray()
        val products = JSONArray()
        for (table in listOf("quick_event_templates", "quick_event_macros")) {
            sql.execSQL("INSERT INTO $table(id,title,created_at_ms,updated_at_ms,canonical_id) VALUES(?,?,?,?,?)",
                arrayOf<Any?>(7751, if (table.endsWith("templates")) "School pickup" else "Morning cycle", earlier, now, uuid()))
        }
        sql.execSQL("""INSERT INTO quick_event_template_fields(id,template_id,label,created_at_ms,updated_at_ms)
            VALUES(7752,7751,'Transport',?,?)""", arrayOf<Any?>(earlier, now))
        listOf(now, earlier).forEachIndexed { i, at ->
            val timerId = timer.insertSession("Riverside walk", at - 60000, if (i == 0) null else at, emptySet())
            val session = ids.canonicalId("sessions", timerId)
            HubContextRuntime.saveTimerLinks(timerId, setOf(first.canonicalId), dock.canonicalId)
            sql.execSQL("""INSERT INTO quick_event_entries(id,title,template_id,macro_id,timestamp_ms,created_at_ms,updated_at_ms,canonical_id)
                VALUES(?,'School pickup',7751,7751,?,?,?,?)""", arrayOf<Any?>(7800 + i, at, at, at, uuid()))
            sql.execSQL("""INSERT INTO quick_event_entry_field_values(id,entry_id,field_id,label,type,value)
                VALUES(?,?,7752,'Transport','TEXT','Bicycle')""", arrayOf<Any?>(7900 + i, 7800 + i))
            db.sinceWhenCounterDao().insert(SinceWhenCounterEntity(title = "Anniversary ${i + 1}", initialTimestamp = at,
                sourceEntityType = "people/person", sourceEntityId = first.canonicalId, sourceTimestampField = "created_at",
                createdAt = at, canonicalId = uuid()))
            db.dao().insertIntake(IntakeEventEntity(substanceId = med, timestampMs = at, timestampUtc = at, dose = 1.0, doseUnit = "mg"))
            sql.execSQL("""INSERT INTO notification_history(event_id,emission_id,event,occurred_at,notification_id,module,title,message,entity_kind,entity_id)
                VALUES(?,?,'POST_SUBMITTED',?,43,'substances','Refill reminder',?,'substances/substance',?)""",
                arrayOf<Any?>(uuid(), uuid(), at, "Reminder $i", medId))
            val purchase = UUID.nameUUIDFromBytes(
                "soldi.banking.transaction.v1:24:$bank:24:${bankKey(i)}".toByteArray(Charsets.UTF_8)
            ).toString()
            val tx = dao.add(FinanceTransaction(accountId = account.id, uuid = purchase, titleId = merchant, amount = "-${12+i}.50",
                currency = "EUR", chainId = null, placeId = dock.canonicalId, personId = personId, personCanonicalId = first.canonicalId,
                notes = "", occurredAt = at, createdAt = at, updatedAt = at))
            val ref = HubEntityRef("soldi", "transaction", purchase)
            tagger.assign(ref, listOf(category.id, tag.id))
            val line = FinanceLineItem(transactionId = tx, name = "Oat bar", quantity = "2", unitPrice = "4.00", productId = product)
            dao.add(line)
            dao.add(FinanceLineItem(transactionId = tx, name = "Orange juice", quantity = "1",
                unitPrice = "${4+i}.50", productId = juice))
            if (i == 0) {
                payments.put(purchase)
                products.put(line.uuid)
            }
            parcels.put(JSONObject().put("id", uuid()).put("title", "Parcel ${i + 1}").put("carrier", "GLS")
                .put("tracking", JSONArray()).put("status", "ARRIVING").put("orderId", order).put("placeId", dock.canonicalId)
                .put("shop", "North Dock").put("pickupCode", "").put("link", "").put("notes", "")
                .put("reminders", false).put("manualFields", JSONArray()).put("events", JSONArray()))
            encounter(at, first.canonicalId, dock.canonicalId, session, 0)
            MutationEventStore.append(sql, MutationEventDraft(transactionId = uuid(), module = "people", eventType = "people.contact.updated",
                entityType = "person", entityId = first.canonicalId, occurredAt = at,
                beforeJson = JSONObject().put("name", "Aster").toString(),
                afterJson = JSONObject().put("name", "Aster Reed").toString()))
        }
        encounter(earlier - 10_000, homonym.canonicalId, null, null, null)
        val shipment = JSONObject().put("format", 1).put("shipments", parcels)
            .put("orders", JSONArray().put(JSONObject().put("id", order).put("title", "Tea set")
                .put("reference", "").put("payments", payments).put("products", products)))
        listOf("packs", "unavailable", "deletedTracking", "notified", "attemptedReminders").forEach { shipment.put(it, JSONArray()) }
        sql.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('shipments.v1',?)", arrayOf<Any?>(shipment.toString()))
        bankArchive()
        archive()
        check(marker.edit().putString("person", first.canonicalId).putString("place", dock.canonicalId).putBoolean("complete", true).commit())
    }

    private fun encounter(at: Long, who: String, where: String?, session: String?, pain: Int?) {
        sql.execSQL("""INSERT INTO sex_encounters(id,inizio,partner_id,luogo_id,timer_session_id,anale,orale,masturbazione,
            gruppo,cruising,sostanze,eiaculazione,dolore,voto,created_at,updated_at)
            VALUES(?,?,?,?,?,0,1,0,0,0,0,0,?,8,?,?)""", arrayOf<Any?>(uuid(), at, who, where, session, pain, at, at))
    }

    /** The third transfer uses another card at the same institution and must stay out of the first group. */
    private fun bankArchive() {
        val transfers = JSONArray()
        val identifiers = JSONArray()
        listOf("1234", "1234", "9876").forEachIndexed { i, number ->
            identifiers.put(bankKey(i))
            transfers.put(JSONObject().put("creditor", JSONObject().put("name", if (i == 2) "Another shop" else "Harbour Market"))
                .put("transaction_amount", JSONObject().put("amount", "${12+i}.50").put("currency", "EUR"))
                .put("credit_debit_indicator", "DBIT").put("status", "BOOK")
                .put("debtor_account_additional_identification",
                    JSONArray().put(JSONObject().put("issuer", "card").put("identification", number)))
                .put("shop_detail", "In store").put("synthetic_field", "Example $i"))
        }
        fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val payload = JSONObject().put("transactions", transfers).toString()
        val tuple = JSONArray().put("Revolut").put(bank).put("transactions_page").put(JSONObject.NULL).put(hash(payload))
        val data = JSONObject().put("bank", "Revolut").put("account_id", bank).put("kind", "transactions_page")
            .put("sha256", hash(payload)).put("payload_json", payload).put("observed_at", Instant.ofEpochMilli(now).toString())
            .put("transaction_ids", identifiers)
        sql.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf<Any?>("soldi.banking.raw.v1." + hash(tuple.toString()), data.toString()))
    }

    private fun archive() {
        NotificationsHistory.query(context, "", null, null, null, null, 2)
        SQLiteDatabase.openDatabase(File(context.noBackupFilesDir, "notifications.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use { archive ->
            listOf(now, earlier).forEachIndexed { i, epoch ->
                val date = Instant.ofEpochMilli(epoch).toString()
                val app = "qa.chat"
                val text = "Morning message $i"
                val sender = JSONObject().put("name", "Linden").put("key", "synthetic-10")
                val payload = JSONObject().put("package", app).put("key", "inbox").put("user", "0").put("captured", date)
                    .put("posted", date).put("channel", "club-1").put("channelName", "Club messages")
                    .put("messaging", true).put("shortcut", "reading").put("title", "Book club").put("text", text)
                    .put("conversationTitle", "Book club").put("isGroup", true)
                    .put("messages", JSONArray().put(JSONObject().put("sender", sender).put("text", text).put("timestamp", date)))
                archive.execSQL("INSERT INTO events(kind,package,nkey,captured,payload) VALUES('POSTED',?,'inbox',?,?)",
                    arrayOf<Any?>(app, date, payload.toString()))
            }
        }
    }
}
