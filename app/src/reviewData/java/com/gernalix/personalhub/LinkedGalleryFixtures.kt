package com.gernalix.personalhub

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import com.gernalix.luoghi.hub.PlacesHubAdapter
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.FinanceAttachmentBackup
import com.gernalix.personalhub.core.database.HubPhotoMediaStore
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.*
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAttachment
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCard
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceChain
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceLineItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceMacro
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceProduct
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceRecurrence
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTitle
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.notifications.api.NotificationsHistory
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.InteractionEnforcement
import com.gernalix.sostanze.data.InteractionRuleEntity
import com.gernalix.sostanze.data.InteractionTargetEntity
import com.gernalix.sostanze.data.MacroEntity
import com.gernalix.sostanze.data.MacroItemEntity
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.data.StockAdjustmentEntity
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceTypes
import com.supercontacts.app.hub.PeopleHubAdapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Only compiled into instrumentation and the explicitly isolated offline preview. */
internal class LinkedGalleryFixtures(private val context: Context) {
    private val guard = LinkedGalleryAccess(context)
    private val db = guard.db
    private val sql = guard.sql
    private val marker = context.getSharedPreferences("synthetic-linked-values", Context.MODE_PRIVATE)
    private val ids = CanonicalIdentityCapsule(context)
    private val tagger get() = HubContextRuntime.tags()
    private val tags = mutableMapOf<Pair<String, String>, String>()
    private val previewOnly = JSONArray()
    private val assigned = linkedSetOf<HubEntityRef>()
    private val now = System.currentTimeMillis() - 3 * 60_000
    private val day = 86_400_000L
    private val zone = ZoneId.systemDefault()
    private val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    private val people = mutableListOf<HubEntityRef>()
    private val places = mutableListOf<HubEntityRef>()
    private val sessions = mutableListOf<String>()
    private val payments = mutableListOf<Pair<Long, String>>()
    private val cart = mutableListOf<List<String>>()
    private val names = listOf("Marta Rossi", "Elia Conti", "Jonas Møller", "Sofie Holm")
    private val locations = listOf("Nordhavn Market", "Canal Market", "Linden Studio", "Sundby Studio")
    val lastPurchaseDay get() = Instant.ofEpochMilli(long("SELECT max(occurredAt) FROM finance_transactions"))
        .atZone(zone).toLocalDate()
    val person get() = checkNotNull(marker.getString("person", null))
    val place get() = checkNotNull(marker.getString("place", null))
    private fun uuid() = UUID.randomUUID().toString()
    private fun moment(daysAgo: Int, hour: Int, minute: Int) =
        today.minusDays(daysAgo.toLong()).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    private fun long(query: String, vararg args: Any?) = sql.query(query, args).use { check(it.moveToFirst()); it.getLong(0) }
    private fun exec(query: String, vararg values: Any?) = sql.execSQL(query, values)
    private fun accountNumber(i: Int) = (1000 + i).toString().padStart(24, '0')
    private fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun key(vararg parts: String) = hash(JSONArray(parts.toList()).toString())

    // Private QA artwork exercises the real thumbnail widths without contacts, files or photos from the device.
    private val portraits by lazy { names.mapIndexed { i, name ->
        tile(name.split(' ').joinToString("") { it.take(1) }, i)
    } }

    private fun tile(glyph: String, variant: Int): ByteArray {
        val palette = intArrayOf(0xffc8eee3.toInt(), 0xffffddc6.toInt(), 0xffcce5ff.toInt(), 0xffebdcff.toInt())
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(palette[variant % palette.size])
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xff203342.toInt()
                textAlign = Paint.Align.CENTER
                textSize = if (glyph.first().isLetter()) 38f else 54f
                isFakeBoldText = glyph.first().isLetter()
            }
            canvas.drawText(glyph, 48f, 48f - (paint.ascent() + paint.descent()) / 2f, paint)
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                check(out.size() in 1..32768)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun privateImage(bytes: ByteArray): String {
        val image = File(context.cacheDir, "gallery-${HubPhotoMediaStore.sha256(bytes)}.png")
        if (!image.exists()) image.writeBytes(bytes)
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", image).toString()
    }

    private suspend fun attach(tx: Long, kind: String, label: String, image: ByteArray, date: Long) {
        val id = uuid()
        val source = privateImage(image)
        db.withTransaction {
            db.financeDao().add(FinanceAttachment(id, tx, kind, source, label, "image/png", date))
            image.inputStream().use { FinanceAttachmentBackup.capture(sql, id, source, it) }
            check(FinanceAttachmentBackup.hasSaved(sql, id, source))
        }
    }

    suspend fun prepare() {
        if (!marker.getBoolean("gallery", false)) {
            check(!marker.contains("started"))
            check(long("SELECT count(*) FROM contacts") + long("SELECT count(*) FROM finance_transactions") == 0L)
            check(marker.edit().putBoolean("started", true).commit())
            contacts()
            visits()
            purchases()
            times()
            parcels()
            stock()
            encounters()
            notifications()
            validate()
            check(marker.edit().putString("person", people.first().canonicalId).putString("place", places.first().canonicalId)
                .putString("profile", DatabaseProfiles.activeProfileId(context))
                .putString("extra", previewOnly.toString()).putBoolean("gallery", true)
                .putBoolean("consistentUnits", true).commit())
        } else if (!marker.getBoolean("consistentUnits", false)) {
            correctDemoUnits()
        }
    }

    /** Four varied pairs. Each tag occurs on two different records. */
    private fun pair(i: Int, a: String, b: String, c: String, d: String) =
        listOf(if (i % 2 == 0) a else c, if (i % 4 < 2) b else d)

    private suspend fun typed(ref: HubEntityRef, namespace: String, names: List<String>) {
        check(names.distinct().size >= 2)
        val tagIds = names.map { name ->
            tags[namespace to name] ?: checkNotNull(tagger.create(namespace, name, acceptNearDuplicate = true).tag).id
                .also { tags[namespace to name] = it }
        }
        if (namespace == HubTagNamespaces.TIMER_EVENTS) {
            val (table, key, column) = when (ref.entityKind) {
                "quick_event_template" -> Triple("quick_event_templates", "quick_event_template_tags","template_id")
                "quick_event_macro" -> Triple("quick_event_macros","quick_event_macro_tags","macro_id")
                else -> Triple("quick_event_entries","quick_event_entry_tags","entry_id")
            }
            val localId = long("SELECT id FROM $table WHERE canonical_id=?",ref.canonicalId)
            tagIds.forEach { exec("INSERT INTO $key($column,tag_id) VALUES(?,?)",localId,it.substringAfterLast(':').toLong()) }
        }
        tagger.assign(ref, tagIds)
        check(assigned.add(ref))
        check(tagger.tags(ref).count { it.id in tagIds } == tagIds.size)
    }

    private fun transient(ref: HubEntityRef, label: String, values: List<String>) {
        check(values.distinct().size >= 2)
        previewOnly.put(JSONObject().put("module", ref.moduleId).put("kind", ref.entityKind).put("id", ref.canonicalId)
            .put("label", label).put("tags", JSONArray(values)))
    }

    private suspend fun contacts() {
        val adapter = PeopleHubAdapter(context)
        val placeAdapter = PlacesHubAdapter(context)
        val custom = uuid()
        val second = uuid()
        listOf("Interests" to custom, "Languages" to second).forEachIndexed { order, (label, id) ->
            exec("INSERT INTO contact_custom_field_definitions(id,title,kind,position,created_at,updated_at) VALUES(?,?,'GENERIC',?,?,?)",
                id, label, order, now - 480 * day, now)
        }
        for (i in names.indices) {
            val location = checkNotNull(placeAdapter.create(HubCreateRequest(locations[i]))).ref
            places += location
            val street = if (i < 2) "Århusgade" else "Strandlodsvej"
            val district = if (i < 2) "Nordhavn" else "Amager Øst"
            val house = listOf("121", "133", "18", "24")[i]
            val postal = if (i < 2) "2150" else "2300"
            val address = "$street $house, $postal Copenhagen, Denmark"
            val lat = listOf(55.705, 55.706, 55.662, 55.661)[i]
            val lon = listOf(12.595, 12.597, 12.617, 12.618)[i]
            val landmark = tile(listOf("🏪", "🥖", "🏢", "🎨")[i], i)
            exec("UPDATE places SET address=?,lat=?,lon=?,radius_m=?,notes=?,source_app=?,photo_uri=? WHERE uuid=?",
                address, lat, lon, if(i<2) 55.0 else 75.0, if (i < 2) "Entrance by the canal" else "Courtyard, first floor",
                "manual", privateImage(landmark), location.canonicalId)
            val geo = JSONObject().put("name", locations[i]).put("category", if (i < 2) "shop" else "office")
                .put("type", if (i < 2) "supermarket" else "architect").put("extratags",
                    JSONObject().put("brand", if (i < 2) "Havn & Co." else "Form Studio")
                        .put("operator", if (i < 2) "Havn Markets" else "Linden Works")
                        .put("wheelchair", if (i < 2) "yes" else "limited"))
                .put("address", JSONObject().put("road", street).put("house_number", house).put("neighbourhood", district)
                    .put("city_district",if(i<2)"Østerbro" else "Sundby").put("state","Capital Region")
                    .put("municipality","Københavns Kommune")
                    .put("city", "Copenhagen").put("postcode", postal).put("country", "Denmark").put("country_code", "dk"))
            exec("""INSERT OR REPLACE INTO place_geo_metadata(place_uuid,latitude_snapshot,longitude_snapshot,source,status,raw_json,search_text,fetched_at)
                VALUES(?,?,?,'nominatim','FOUND',?,?,?)""", location.canonicalId, lat, lon, geo.toString(), address, now)
            exec("""INSERT INTO place_aliases(place_uuid,alias,app_scope,created_at,updated_at)
                VALUES(?,?, 'Google Timeline',?,?)""",location.canonicalId, if (i<2)"Harbour shop" else "Studio",now-180*day,now)
            exec("""INSERT OR REPLACE INTO place_geofence_configs(place_uuid,enabled,enter_enabled,exit_enabled,
                enter_action,exit_action,created_at,updated_at) VALUES(?,0,1,1,?,'NOTIFY',?,?)""",
                location.canonicalId, if (i<2)"NOTIFY" else "AUTOMATIC_VISIT",now-180*day,now)
            typed(location, HubTagNamespaces.PLACES, pair(i,"bybike","groceries","metro","office"))

            val person = checkNotNull(adapter.create(HubCreateRequest(names[i]))).ref
            people += person
            val user = listOf("marta.rossi","elia.conti","jonas.moller","sofie.holm")[i]
            val id = long("SELECT id FROM contacts WHERE public_id=?", person.canonicalId)
            var position = 1
            fun field(type: String, value: String, source: String = "manual", country: String? = null, definition: String? = null) {
                exec("""INSERT INTO contact_fields(contact_id,field_type,value,normalized_value,sort_value,added_at,edited_at,position,
                    is_primary,source,country_code,description,custom_definition_id) VALUES(?,?,?,?,?,?,?,?,1,?,?,?,?)""",
                    id,type,value,value.lowercase(),value.lowercase(),now - (460+i)*day,now-i*day,position++,source,country,
                    when (type) { "phone" -> "Mobile"; "address" -> "Office"; "address_2" -> "Home"; "email" -> "Work"
                        else -> "Updated in December" },definition)
            }
            field("company",if (i < 2) "Form Studio" else "Linden Workshop")
            field("nationality",if (i < 2) "Italy" else "Denmark", country=if (i < 2) "IT" else "DK")
            field("age",today.minusYears(if (i % 2 == 0) 33 else 38).minusDays((i+12).toLong()).toString(),"birth_date")
            val photo = HubPhotoMediaStore.stageOriginal(portraits[i], "image/png")
            try {
                field("photo", photo.reference)
                guard.attachPhoto(id)
            } finally {
                HubPhotoMediaStore.discard(photo.reference)
            }
            field("address",location.canonicalId,"luoghi")
            exec("UPDATE contact_fields SET latitude=?,longitude=? WHERE contact_id=? AND field_type='address'", lat, lon, id)
            field("address_2",if (i % 2 == 0) "Nørrebrogade 54, 2200 Copenhagen, Denmark" else "Gothersgade 21, 1123 Copenhagen, Denmark")
            field("nickname",listOf("Marti","Eli","Jo","Fie")[i])
            field("note",listOf("Met at the harbour book fair","Plays piano in a jazz quartet","Runs on Sundays","Bakes sourdough")[i])
            val digits = "120255501${20 + i}"
            field("phone", "+1 202 555 01${20+i}")
            exec("""INSERT INTO contact_messaging_links(contact_id,platform,normalized_phone,deep_link,
                generation_status,verification_status,last_scan_at,created_at,updated_at)
                VALUES(?,'whatsapp',?,?,'link_generated',?,?,?,?)""",
                id,digits,"https://wa.me/$digits",if (i < 2) "manually_confirmed" else "unverified",
                now-i*day,now-300*day,now-i*day)
            for (pass in 0..1) {
                exec("INSERT INTO contact_initiatives(contact_id,timestamp_utc,initiative_type) VALUES(?,?,?)",
                    id, now-(2+i+pass*5)*day, if ((i+pass)%2 == 0) "SELF" else "OTHER")
            }
            field("email","$user@example.org")
            field("telegram",user.replace('.','_'))
            field("link","https://example.org/studio/$user")
            field("instagram_username",user)
            field("facebook_user_id","108900213${i+1}")
            field("grindr_nick",listOf("PaperBoat","VinylSide","TrailRun","SourCherry")[i])
            field("custom",if (i % 2 == 0) "Photography" else "Live music",definition=custom)
            field("custom",if (i < 2) "Italian" else "Danish",definition=second)
            typed(person,HubTagNamespaces.PEOPLE,pair(i,"cycling","design","bookclub","friends"))
        }
        // Multiple edits of each entity, independent of homonyms or the current month.
        repeat(2) { pass ->
            people.forEachIndexed { i, who ->
                MutationEventStore.append(sql, MutationEventDraft(transactionId=uuid(), module="people", eventType="people.contact.updated",
                    entityType="person", entityId=who.canonicalId, occurredAt=now-(pass*5+i)*day,
                    beforeJson=JSONObject().put("name",names[i]).put("company","Studio").toString(),
                    afterJson=JSONObject().put("name",names[i]).put("company",if(i<2)"Form Studio" else "Linden Workshop").toString()))
            }
        }
    }

    private fun visits() {
        repeat(8) { i ->
            val j = i % 4
            val place = places[j].canonicalId
            val visit = uuid()
            val start = moment(1 + i * 3, 10 + j * 2, 15)
            val end = start + (if(j<2) 45 else 90) * 60000L
            val via = if (i % 2 == 0) "Luoghi" else "Luoghi geofence automatic"
            val reason = if (j<2) "Weekly groceries" else "Workshop"
            for ((action,time) in listOf("CHECK_IN" to start, "CHECK_OUT" to end)) {
                exec("""INSERT INTO place_events(event_uuid,session_uuid,place_id,event_type,timestamp,lat,lon,accuracy_m,source,notes)
                    SELECT ?,?,uuid,?,?,lat,lon,8.0,?,? FROM places WHERE uuid=?""",uuid(),visit,action,time,via,reason,place)
            }
            exec("UPDATE places SET first_check_in_at_place=? WHERE uuid=?",start,place)
            val attempt=uuid()
            exec("""INSERT INTO check_in_attempts(id,started_at,finished_at,source,stage,outcome,lat,lon,accuracy_m,selected_place_id,matched_place_id)
                SELECT ?,?,?,?,'FINISHED','SUCCESS',lat,lon,8.0,uuid,uuid FROM places WHERE uuid=?""",
                attempt, start-1500, start, via, place)
            val labels = pair(i,"morning","shopping","afternoon","workshop")
            transient(HubEntityRef("places","visit","$visit/$place"),locations[j],labels)
            transient(HubEntityRef("places","attempt",attempt),locations[j],labels)
        }
        // Independent, locally stored route examples. Never start a location request.
        repeat(4) { i ->
            val from = i/2
            val to = 2 + i%2
            val metres = if (i%2==0) 7400L else 7850L
            exec("""INSERT INTO route_distance_cache(origin_place_id,destination_place_id,travel_mode,provider,
                distance_meters,duration_seconds,computed_at,origin_latitude_snapshot,origin_longitude_snapshot,
                destination_latitude_snapshot,destination_longitude_snapshot,origin_version,destination_version,metadata)
                SELECT a.uuid,b.uuid,'BICYCLE','google_routes',?,?,?,a.lat,a.lon,b.lat,b.lon,a.updated_at,b.updated_at,'{}'
                FROM places a, places b WHERE a.uuid=? AND b.uuid=?""",
                metres,if(i%2==0) 1680 else 1860,now-(i+2)*day,places[from].canonicalId,places[to].canonicalId)
            val id=long("SELECT id FROM route_distance_cache WHERE origin_place_id=? AND destination_place_id=?",
                places[from].canonicalId,places[to].canonicalId)
            transient(HubEntityRef("places","trip",id.toString()),"${locations[from]} → ${locations[to]}",
                pair(i,"commute","harbour","errands","canal"))
        }
    }

    private data class Item(val name: String, val count: Int, val price: String, val first: String, val second: String)

    private suspend fun purchases() {
        val dao = db.financeDao()
        val food = FinanceAccount(uuid(), "Revolut (DKK)", "DKK", "5700.00", now - 800*day)
        val home = FinanceAccount(uuid(), "Lunar (DKK)", "DKK", "4500.00", now - 780*day)
        listOf(food, home).forEach { dao.add(it) }
        typed(HubEntityRef("soldi", "account", food.id), HubTagNamespaces.SOLDI, listOf("weekend", "office"))
        typed(HubEntityRef("soldi", "account", home.id), HubTagNamespaces.SOLDI, listOf("monthly", "home"))
        val accounts = listOf(food, food, home, home)
        val accountIds = listOf("a".repeat(24), "a".repeat(24), "b".repeat(24), "b".repeat(24))
        val merchantNames = listOf("Nordhavn Market", "Canal Market", "Havn Pharmacy", "Form Studio")
        val sellers = merchantNames.map { dao.add(FinanceTitle(name = it)) }
        val chains = listOf("Havn & Co.", "Sund Apotek", "Form & Living").map { dao.add(FinanceChain(name=it)) }
        val bankNames = listOf("Revolut","Revolut","Lunar","Lunar")
        val last = listOf("3718","0524","3718","7231")
        val categories = listOf("Groceries","Bakery","Health","Home").map {
            checkNotNull(tagger.create(HubTagNamespaces.SOLDI_CATEGORY,it,kind=HubTagKinds.CATEGORY).tag).id
        }
        val titleTags = listOf("pantry" to "weekend", "breakfast" to "office", "wellness" to "monthly", "home" to "gifts",
            "pantry" to "office", "breakfast" to "weekend", "wellness" to "home", "monthly" to "gifts")
        val lines = listOf(
            listOf(Item("Oat milk",2,"18.50","vegan","pantry"), Item("Rye bread",1,"34.00","bakery","breakfast"),Item("Blueberries",1,"22.00","fruit","fresh")),
            listOf(Item("Rye bread",1,"34.00","bakery","office"),Item("Cinnamon bun",2,"24.00","breakfast","sweet")),
            listOf(Item("Careva",1,"89.50","pharmacy","refill"),Item("Travel case",1,"25.00","travel","health")),
            listOf(Item("Linen napkins",4,"39.00","linen","kitchen"), Item("Stoneware cup",2,"52.00","ceramics","gift")),
            listOf(Item("Oat milk",3,"18.50","vegan","office"),Item("Blueberries",2,"22.00","fruit","breakfast")),
            listOf(Item("Cinnamon bun",1,"24.00","bakery","sweet"), Item("Rye bread",1,"34.00","fresh","pantry")),
            listOf(Item("Norvella",1,"76.00","pharmacy","health"),Item("Travel case",2,"25.00","travel","refill")),
            listOf(Item("Stoneware cup",1,"52.00","ceramics","kitchen"), Item("Linen napkins",2,"39.00","linen","gift")),
        )
        val illustrations = mapOf(
            "Oat milk" to "🥛", "Rye bread" to "🍞", "Blueberries" to "🫐", "Cinnamon bun" to "🥐",
            "Careva" to "💊", "Norvella" to "🧴", "Travel case" to "👝", "Linen napkins" to "🧺", "Stoneware cup" to "☕",
        )
        val products = lines.flatten().map { it.name }.distinct().associateWith { dao.add(FinanceProduct(name=it)) }
        val recurrences = sellers.indices.map { j ->
            val t = FinanceRecurrence(title=listOf("Market basket","Office breakfast","Monthly refill","Studio order")[j],
                amount="-${lines[j].sumOf { it.price.toBigDecimal() * it.count.toBigDecimal() }}",currency="DKK",
                accountId=accounts[j].id, personId=long("SELECT id FROM contacts WHERE public_id=?",people[j].canonicalId),
                personCanonicalId=people[j].canonicalId,placeId=places[j].canonicalId,
                chain=listOf("Havn & Co.","Havn & Co.","Sund Apotek","Form & Living")[j],
                notes="Shared expenses",dayOfMonth=12+j,startDate=today.minusMonths(6).toString(),
                endDate=today.plusMonths(6).toString(),reminderDaysBefore=2,enabled=false)
            dao.add(t)
            typed(HubEntityRef("soldi", "recurrence", t.id), HubTagNamespaces.SOLDI, titleTags[j+4].toList())
            t.id
        }
        val macro = FinanceMacro(title="Kitchen & travel",accountId=home.id,currency="DKK",
            occurredAt=moment(2,11,45), notes="Saturday errands")
        dao.add(macro)
        typed(HubEntityRef("soldi", "macro", macro.id), HubTagNamespaces.SOLDI, listOf("home", "weekend"))
        val bankPages = mutableMapOf<String, JSONArray>()
        val transactionKeys = mutableMapOf<String, JSONArray>()
        lines.forEachIndexed { i, items ->
            val j = i % 4
            val bank = bankNames[j]
            val account = accounts[j]
            val rawId = accountIds[j]
            val id = accountNumber(i)
            val txUuid = UUID.nameUUIDFromBytes("soldi.banking.transaction.v1:24:$rawId:24:$id".toByteArray()).toString()
            val person = people[j].canonicalId
            val personId = long("SELECT id FROM contacts WHERE public_id=?",person)
            val at = if (i == 0) now-3600000 else moment(if (i<4) 1 else if (i<6) 32 else 2, 19-j*3, 10+j*5)
            val date = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()
            val total = items.sumOf { it.price.toBigDecimal() * it.count.toBigDecimal() }.toPlainString()
            val transaction = FinanceTransaction(uuid=txUuid,accountId=account.id,titleId=sellers[j],amount="-$total",currency=account.currency,
                chainId=chains[listOf(0,0,1,2)[j]], placeId=places[j].canonicalId,personId=personId,personCanonicalId=person,
                fromReceipt=true,notes=listOf("Sunday brunch","Breakfast for the studio","Monthly supplies","Delivery to the studio")[j],
                occurredAt=at,createdAt=at,updatedAt=at,recurrenceId=recurrences[j],occurrenceKey="${recurrences[j]}:$date",
                macroId=macro.id.takeIf { i >= 6 },reminderAt=at-2*day)
            val tx = dao.add(transaction)
            attach(tx, "PHOTO_URI", "${merchantNames[j]} · $date", tile("🧾", j), at)
            payments.add(tx to txUuid)
            val ref = HubEntityRef("soldi","transaction",txUuid)
            typed(ref,HubTagNamespaces.SOLDI,titleTags[i].toList())
            tagger.assign(ref, listOf(categories[j]))
            val goods = mutableListOf<String>()
            for (item in items) {
                val line = FinanceLineItem(transactionId=tx,name=item.name,quantity=item.count.toString(),unitPrice=item.price,
                    productId=products.getValue(item.name))
                dao.add(line)
                attach(tx, "PHOTO_ITEM:${line.uuid}", item.name, tile(illustrations.getValue(item.name), j), at)
                goods += line.uuid
                transient(HubEntityRef("soldi","line_item",line.uuid),item.name,listOf(item.first,item.second))
            }
            cart += goods
            val transfer = JSONObject().put("creditor",JSONObject().put("name", merchantNames[j]))
                .put("transaction_amount",JSONObject().put("amount",total).put("currency",account.currency))
                .put("credit_debit_indicator","DBIT").put("booking_date",date).put("transaction_date",date)
                .put("transaction_id",id).put("status","BOOK").put("remittance_information",JSONArray().put(merchantNames[j]))
                .put("bank_transaction_code", JSONObject().put("description","Card purchase"))
                .put("debtor_account_additional_identification",
                    JSONArray().put(JSONObject().put("issuer","card").put("identification",last[j])))
                .put("terminal",if (j<2) "Contactless" else "Online")
                .put("location",JSONObject().put("town","Copenhagen").put("country","DK"))
            bankPages.getOrPut(rawId) { JSONArray() }.put(transfer)
            transactionKeys.getOrPut(rawId) { JSONArray() }.put(id)
            if (i < 4) {
                val key = UUID.nameUUIDFromBytes("bank-card:$bank:${last[j]}".toByteArray()).toString()
                dao.putCard(FinanceCard(key,"$bank •••• ${last[j]}",if(j%2==0)"Mastercard" else "Visa",bank,
                    account.id,last[j],"0${5+j}/30","Active",null))
                transient(HubEntityRef("soldi","card",key),"$bank •••• ${last[j]}",
                    pair(j,"daily","shopping","online","travel"))
            }
        }
        bankPages.forEach { (rawId, transfers) ->
            val bank = bankNames[accountIds.indexOf(rawId)]
            val payload = JSONObject().put("transactions",transfers).toString()
            val tuple = JSONArray().put(bank).put(rawId).put("transactions_page").put(JSONObject.NULL).put(hash(payload))
            val data = JSONObject().put("bank",bank).put("account_id",rawId).put("kind","transactions_page")
                .put("sha256",hash(payload)).put("payload_json",payload).put("observed_at",Instant.ofEpochMilli(now).toString())
                .put("transaction_ids", transactionKeys.getValue(rawId))
            exec("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)","soldi.banking.raw.v1."+hash(tuple.toString()),data.toString())
        }
    }

    private suspend fun timerDefinitions() {
        val root = sql.query("SELECT json FROM snapshot WHERE id=1").use {
            if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject().put("installAtMs",now-day*40)
        }
        check(listOf("chains", "timeFenceRules").all { (root.optJSONArray(it)?.length() ?: 0) == 0 })
        val legacy = root.optJSONArray("tags") ?: JSONArray()
        val counters = listOf("studio","design","outdoors","focus")
        for (namespace in listOf(HubTagNamespaces.TIMER_NOW, HubTagNamespaces.TIMER_EVENTS)) {
            val names = if (namespace == HubTagNamespaces.TIMER_NOW) counters else listOf("studio","sketch","outdoors","routine")
            names.forEachIndexed { n, name ->
                val key = 9201L + n
                tags[namespace to name] = tagger.createStable("$namespace:$key", namespace, name).id
                if (namespace == HubTagNamespaces.TIMER_NOW) legacy.put(JSONObject()
                    .put("id",key).put("name",name).put("activeChildrenCount",0).put("totalMs",0)
                    .put("showInTimeline",true).put("notificationType","NONE"))
            }
        }
        val chains = JSONArray()
        val alerts = JSONArray()
        val labels = listOf("Studio start","Camera walk","Poster layout","Evening walk")
        val reminders = listOf("Review the last sketch", "Pack the camera", "Export a proof", "Charge the batteries")
        for (i in 0..3) {
            val tagIds = JSONArray(pair(i,"studio","design","outdoors","focus").map { 9201L + counters.indexOf(it) })
            val steps = JSONArray()
            val studio = i % 2 == 0
            val topics = if (studio) listOf("Harbour gardens","Design review","Studio notes")
                else listOf("Gather lenses","Photo walk","Field notes")
            for ((n, title) in topics.withIndex()) steps.put(JSONObject()
                .put("name", title).put("tagIds",tagIds)
                .put("link", "https://" + (if (studio) "studio" else "photos") + ".example.org/" + listOf("plan","brief","journal")[n]))
            chains.put(JSONObject().put("id", 9301+i).put("name", labels[i]).put("steps",steps))
            alerts.put(JSONObject().put("id", 9401+i).put("message", reminders[i])
                .put("isEnabled",i<2).put("trigger",if (i<2) "ON_START" else "ON_STOP")
                .put("scope",if(studio) "ALWAYS" else "ONE_TIME")
                .put("matchMode",if(i<2) "AND" else "OR")
                .put("delivery","NOTIFICATION").put("tagIds",tagIds).put("cooldownMs",1800000)
                .put("randomAlertsEnabled",i>=2).put("randomAlertsCount",if(i>=2) 2 else 0)
                .put("randomAlertsWindow","DAY").put("randomAlertIdentity",uuid()))
        }
        root.put("timeFenceRules",alerts).put("chains",chains).put("tags",legacy)
        val json = root.toString()
        db.withTransaction {
            exec("INSERT INTO snapshot(id,json,saved_at_ms) VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET json=excluded.json,saved_at_ms=excluded.saved_at_ms", json, now)
            CanonicalIdentityCapsule.synchronizeTimerAlertIdentities(sql, json)
        }
        check(long("SELECT count(*) FROM hub_entities WHERE local_table='snapshot.timeFenceRules' AND lifecycle='ACTIVE'") == 4L)
    }

    private suspend fun times() {
        timerDefinitions()
        val timer = guard.timer
        val fields = listOf(Triple("Project","TEXT","Harbour gardens"),Triple("Stage","CHOICE","Concept"),
            Triple("Mode","CHOICE","In person"),Triple("Sketches","NUMBER","3"),Triple("Reviewed","BOOLEAN","true"))
        val templates = listOf("Design review","Sketch walk")
        val macros = listOf("Studio morning","Field notes")
        for (i in 0..1) {
            for ((type, label) in listOf("templates" to templates[i],"macros" to macros[i])) {
                val canonical = uuid()
                val isTemplate = type == "templates"
                exec("""INSERT INTO quick_event_$type(id,title,sort_order,created_at_ms,updated_at_ms,canonical_id)
                     VALUES(?,?,?,?,?,?)""",8300+i,label,i,now-day*40,now,canonical)
                typed(HubEntityRef("timer", if (isTemplate) "quick_event_template" else "quick_event_macro",canonical),
                    HubTagNamespaces.TIMER_EVENTS, listOf(if(i==0)"studio" else "outdoors",if (isTemplate)"sketch" else "routine"))
            }
            exec("INSERT INTO quick_event_macro_actions(macro_id,template_id,display_order) VALUES(?,?,0)",8300+i,8300+i)
            fields.forEachIndexed { n, (label, type, text) ->
                val choices = when (label) {
                    "Stage" -> listOf("Concept","Draft","Final")
                    "Mode" -> listOf("In person","Remote")
                    else -> emptyList()
                }
                exec("""INSERT INTO quick_event_template_fields(id,template_id,label,type,required,default_value,choice_options_json,display_order,created_at_ms,updated_at_ms)
                    VALUES(?,?,?,?,1,?,?,?,?,?)""",9000+i*10+n,8300+i,label,type,text,JSONArray(choices).toString(),n,now-day*40,now)
            }
        }
        for (i in 0..3) {
            val j = i%2
            val start = if (i==0) now-1840000 else moment(i*3,11,15)
            val sessionTags = pair(i,"studio","design","outdoors","focus")
            val localTags = sessionTags.map { tags.getValue(HubTagNamespaces.TIMER_NOW to it).substringAfterLast(':').toLong() }.toSet()
            val timerId=timer.insertSession(if (j==0) "Harbour gardens" else "Photo walk", start, if(i==0) null else start+3000000, localTags)
            if (i==0) {
                val root = sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); JSONObject(it.getString(0)) }
                root.put("activeChainRun",JSONObject().put("chainId",9301).put("stepIndex",0).put("currentSessionId",timerId))
                exec("UPDATE snapshot SET json=? WHERE id=1",root.toString())
            }
            // Completed sessions can show their planned duration without arming live alerts.
            if (i != 0) exec("UPDATE sessions SET expected_end_ms=? WHERE id=?", start + 3600000, timerId)
            val session=ids.canonicalId("sessions",timerId)
            sessions += session
            HubContextRuntime.saveTimerLinks(timerId,setOf(people[j].canonicalId),places[2+j].canonicalId)
            typed(HubEntityRef("timer","session",session),HubTagNamespaces.TIMER_NOW,pair(i,"studio","design","outdoors","focus"))
            val at = start+720000
            val entryId = uuid()
            exec("""INSERT INTO quick_event_entries(id,title,template_id,macro_id,timestamp_ms,created_at_ms,updated_at_ms,canonical_id)
                 VALUES(?,?,?,?,?,?,?,?)""",8600+i,templates[j],8300+j,8300+j,at,at,at,entryId)
            val entry = HubEntityRef("timer","quick_event_entry",entryId)
            HubContextRuntime.createContext(listOf(entry to "anchor",people[j] to "participant",places[2+j] to "participant"))
            typed(entry,HubTagNamespaces.TIMER_EVENTS,pair(i,"studio","sketch","outdoors","routine"))
            fields.forEachIndexed { n, (label, type, text) ->
                val value = when {
                    j==1 && label=="Sketches" -> "5"
                    j==1 && label=="Reviewed" -> "false"
                    else -> text
                }
                exec("""INSERT INTO quick_event_entry_field_values(entry_id,field_id,label,type,value,display_order)
                    VALUES(?,?,?,?,?,?)""",8600+i,9000+j*10+n,label,type,value,n)
            }
            for (countdown in listOf(false,true)) {
                val c=uuid()
                val atCounter = if(countdown) moment(-(i+1)*8,18,0) else moment(186+i*27,17,15)
                val title = if (countdown) listOf("Studio tour","Canal walk","Poster deadline","Street photography")[i]
                    else listOf("First project with Marta","Met Elia","First exhibition with Marta","Elia joined the studio")[i]
                db.sinceWhenCounterDao().insert(SinceWhenCounterEntity(title=title,
                    description=if(countdown)listOf("Open studios, meet at the gate","Bring a sketchbook","Print four A2 copies","Sunset by the harbour")[i]
                        else listOf("Urban gardens in Nordhavn","A walk along the waterfront","Our summer show","First day in the new space")[i],
                    initialTimestamp=atCounter,endTimestamp=if(!countdown && i==3) now-2*day else null,
                    sourceEntityType="people/person",sourceEntityId=people[j].canonicalId,sourceTimestampField="created_at",
                    displayUnitsJson="""["MONTHS","DAYS","HOURS"]""",colorArgb=listOf(0xFF007A79L,0xFF3767A2L,0xFF994D39L,0xFF804199L)[i],
                    createdAt=now-20*day,canonicalId=c,mode=if(countdown) CounterModes.COUNTDOWN else CounterModes.SINCE_WHEN))
                typed(HubEntityRef("since_when","counter",c),if(countdown)HubTagNamespaces.COUNTDOWN else HubTagNamespaces.SINCE_WHEN,
                    if (countdown) pair(i,"studio","plans","photo","calendar") else pair(i,"design","friends","cycling","studio"))
            }
        }
    }

    private fun parcels() {
        val rows=JSONArray()
        val orders = JSONArray()
        repeat(2) { j ->
            val owner=uuid()
            val title=if (j==0) "Kitchen textiles & ceramics" else "Home pharmacy"
            transient(HubEntityRef("shipments", "order", owner), title,
                if (j == 0) listOf("home", "pickup") else listOf("essentials", "pickup"))
            val txIndex = if (j==0) 3 else 2
            orders.put(JSONObject().put("id",owner).put("title",title).put("reference","CPH-62${14+j}")
                .put("sender","orders@example.org")
                .put("payments",JSONArray().put(payments[txIndex].second)).put("products",JSONArray(cart[txIndex])))
            repeat(2) { p ->
                val i = j*2+p
                val id=uuid()
                val label=listOf("Linen napkins","Stoneware cups","Careva refill","Travel case")[i]
                val carrier = if (j==0) "POSTNORD" else "GLS"
                val code = "358172${743+i}"
                val status = if(p==0)"ARRIVING" else "PICKUP"
                val eta=today.plusDays(if(p==0)2 else -1).toString()
                val deadline=today.plusDays((p+4).toLong()).toString()
                val event=uuid()
                val trace=JSONObject().put("id",event).put("date",Instant.ofEpochMilli(now-i*3600000).toString())
                    .put("status",status).put("note",if(p==0)"Sorted in Copenhagen" else "At the collection point")
                    .put("source", if (j==0) "dispatch@example.org" else "pickup@example.net").put("messageKeys",JSONArray().put("notice-$i")).put("signature",hash(code))
                    .put("eta",eta).put("deadline",deadline)
                val earlier = JSONObject().put("id",uuid()).put("date",Instant.ofEpochMilli(now-(i+28)*3600000L).toString())
                    .put("status","ARRIVING").put("note","Handed to carrier").put("messageKeys",JSONArray())
                    .put("eta",eta).put("deadline",deadline)
                rows.put(JSONObject().put("id",id).put("title",label).put("carrier",carrier)
                    .put("tracking",JSONArray().put(code)).put("status",status).put("orderId",owner)
                    .put("placeId",places[j].canonicalId).put("shop",locations[j]).put("pickupCode","${5283+i}")
                    .put("link",if (j==0)"https://www.postnord.dk/track?shipment=$code" else "https://gls.dk/track?match=$code")
                    .put("eta",eta).put("deadline",deadline).put("statusEventId",event).put("etaEventId",event)
                    .put("deadlineEventId",event).put("notes",if (p==0)"Collect after work" else "Bring photo ID")
                    .put("reminders",false).put("manualFields",JSONArray().put("title")).put("events",JSONArray().put(earlier).put(trace)))
                transient(HubEntityRef("shipments","shipment",id),label,pair(i,"essentials","home","pickup","travel"))
            }
        }
        val state = JSONObject().put("format",1).put("shipments",rows).put("orders",orders)
        listOf("packs","unavailable","deletedTracking","notified","attemptedReminders").forEach { state.put(it,JSONArray()) }
        exec("INSERT INTO hub_preferences(namespace,json) VALUES('shipments.v1',?)",state.toString())
    }

    private val substances = listOf("Careva", "Norvella", "Magnesium", "Vitamin C")
    private val doses = listOf(10.0, 5.0, 100.0, 250.0)

    /** Upgrade only untouched examples from the first B review, keeping IDs, tags and user edits. */
    private suspend fun correctDemoUnits() {
        if (context.packageName != "com.gernalix.personalhub.qa1191220" ||
            marker.getString("profile", null) != DatabaseProfiles.activeProfileId(context)) return
        db.withTransaction {
            for ((i, name) in substances.withIndex()) {
                val id = long("""SELECT coalesce(max(s.id),0) FROM substances s
                    JOIN interaction_rules r ON r.source_substance_id=s.id AND r.id=?
                    WHERE s.name=? AND s.stock_unit='tablets' AND s.stock_current=?
                        AND s.dose_unit='mg' AND s.dose_per_intake=?
                        AND 1=(SELECT count(*) FROM stock_adjustments WHERE substance_id=s.id)
                        AND 1=(SELECT count(*) FROM stock_adjustments WHERE substance_id=s.id
                            AND delta=30 AND resulting_stock=30 AND note='New pack')
                        AND 2=(SELECT count(*) FROM intake_events WHERE substance_id=s.id)
                        AND 2=(SELECT count(*) FROM intake_events WHERE substance_id=s.id AND dose_unit='mg'
                            AND dose=s.dose_per_intake AND quantity=1 AND applied_stock_delta=-1)""",
                    570L+i, name, 24.0-i, doses[i])
                if (id == 0L) continue
                val opening = (26.0 - i) * doses[i]
                exec("UPDATE substances SET stock_current=stock_current*dose_per_intake,stock_unit='mg' WHERE id=?", id)
                exec("UPDATE stock_adjustments SET delta=?,resulting_stock=?,note='Opening stock' WHERE substance_id=?", opening, opening, id)
                exec("UPDATE intake_events SET applied_stock_delta=-dose WHERE substance_id=?", id)
            }
        }
        check(marker.edit().putBoolean("consistentUnits", true).commit())
    }

    private suspend fun stock() {
        val dao = db.dao()
        val med = substances.mapIndexed { i,name ->
            val owner = dao.insertSubstance(SubstanceEntity(name=name,canonicalName=name.lowercase(),
                type=if(i<2)SubstanceTypes.FARMACO else SubstanceTypes.INTEGRATORE,
                stockCurrent=(24.0-i)*doses[i],stockUnit="mg",dosePerIntake=doses[i],doseUnit="mg",dailyFrequency=1,
                startEpochDay=today.minusDays(18).toEpochDay(),endEpochDay=today.plusDays(60).toEpochDay(),forever=false,
                doseTimesCsv=if (i%2==0)"08:00" else "19:00",daysMask=if(i%2==0) 31 else 127,prn=i%2==1))
            val ref=HubEntityRef("substances","substance",ids.canonicalId("substances",owner))
            typed(ref,HubTagNamespaces.SUBSTANCES,pair(i,"morning","refill","evening","routine"))
            val at=moment(18-i,10,20)
            val opening = (26.0 - i) * doses[i]
            dao.insertStockAdjustment(StockAdjustmentEntity(substanceId=owner,timestampMs=at,timestampUtc=at,
                delta=opening,note="Opening stock",resultingStock=opening))
            val stock = long("SELECT id FROM stock_adjustments WHERE substance_id=? AND timestamp_ms=?", owner, at)
            transient(HubEntityRef("substances", "stock", stock.toString()), "Opening stock · $name",
                pair(i, "pharmacy", "monthly", "reserve", "reorder"))
            val doctor=people[3].canonicalId
            val rx = if(i<2) {
                val purchase = payments[if (i==0) 2 else 6]
                val date = today.minusDays(if (i==0) 1 else 2)
                val rxId = dao.insertPrescription(PrescriptionEntity(substanceId=owner,prescriptionEpochDay=date.toEpochDay(),
                    prescriptionDateUtc=date.toString(),quantityPrescribed=30.0,refillEveryMonths=1,
                    alertRefill=false,orderEpochDay=date.minusDays(1).toEpochDay(),packageDoseCount=30,remainingDoses=24-i,
                    doseMg=doses[i],frequencyPeriod="DAY",frequencyCount=1,doctorContactId=long("SELECT id FROM contacts WHERE public_id=?",doctor),
                    doctorCanonicalId=doctor,financeTransactionId=purchase.first,transactionCanonicalId=purchase.second))
                typed(HubEntityRef("substances","prescription",ids.canonicalId("prescriptions",rxId)),HubTagNamespaces.SUBSTANCES,
                    listOf("refill",if (i==0) "morning" else "evening"))
                rxId
            } else null
            repeat(2) { n ->
                val stamp = moment(1+n,if(i%2==0) 8 else 19,5+i)
                val intake = dao.insertIntake(IntakeEventEntity(substanceId=owner,timestampMs=stamp,timestampUtc=stamp,
                    dose=doses[i],doseUnit="mg",tapGroupId=uuid(),quantity=1.0,appliedStockDelta=-doses[i],prescriptionId=rx))
                typed(HubEntityRef("substances","intake",ids.canonicalId("intake_events",intake)),HubTagNamespaces.SUBSTANCES,
                    pair(i+n*2,"morning","athome","evening","travel"))
            }
            repeat(2) { n ->
                val emission=uuid()
                val label=if(n==0)"Daily check" else "Supply reminder"
                val message = if(n==0) "Review today’s entry for $name" else "$name · Next refill on ${today.plusDays((i+14).toLong())}"
                val planned = moment(i+1, if(n==0)8 else 17, 0)
                val attempted = planned + if(n==0) 15000 else 30000
                for ((offset, event) in listOf("POST_ATTEMPT","POST_SUBMITTED",if(n==0) "CLICKED" else "DISMISSED").withIndex()) {
                    exec("""INSERT INTO notification_history(event_id,emission_id,event,occurred_at,notification_id,module,title,message,
                        entity_kind,entity_id,channel,attempted_at,scheduled_at) VALUES(?,?,?,?,?,'substances',?,?,'substances/substance',?,?,?,?)""",
                        uuid(),emission,event,attempted+listOf(0,250,8500)[offset],870+i*2+n,
                        if(offset==0) label else null,if(offset==0) message else null,ref.canonicalId,
                        if(n==0)"daily_check" else "stock_reminder",attempted,planned)
                }
                transient(HubEntityRef("notifications","reminder",emission),label,pair(i*2+n,"routine","home","refill","travel"))
            }
            owner
        }
        dao.insertMacros(listOf(MacroEntity(451,"Breakfast"),MacroEntity(452,"Evening kit")))
        dao.insertMacroItems(med.mapIndexed { i,id -> MacroItemEntity(macroId=451L+(i%2),substanceId=id) })
        for(i in 0..1) typed(HubEntityRef("substances","macro",ids.canonicalId("macros",451+i)),
            HubTagNamespaces.SUBSTANCES,listOf("routine",if (i==0)"morning" else "evening"))
        dao.insertInteractionRules(med.mapIndexed { i,id -> InteractionRuleEntity(id=570L+i,sourceSubstanceId=id,
            avoidBeforeHours=1.0+i%2,avoidAfterHours=2.0+i%2,
            enforcement=if(i<2) InteractionEnforcement.BLOCK else InteractionEnforcement.WARN) })
        dao.insertInteractionTargets(med.mapIndexed { i,_ -> InteractionTargetEntity(ruleId=570L+i,targetSubstanceId=med[(i+2)%4]) })
        repeat(4) { i -> typed(HubEntityRef("substances","interaction_rule",ids.canonicalId("interaction_rules",570+i)),
            HubTagNamespaces.SUBSTANCES,pair(i,"morning","spacing","evening","routine")) }
    }

    private fun encounters() {
        // Fictional adults, no real media or external links are opened.
        repeat(4) { i ->
            val id=uuid()
            val at=moment(10+(i/2)*8,20+(i%2),15)
            val note=listOf("After dinner", "Friday evening", "Long weekend", "On the way back from the show")[i]
            val active = if(i%2==0) 1 else 0
            exec("""INSERT INTO sex_encounters(id,inizio,fine,partner_id,luogo_id,timer_session_id,sesh_id,orgia_id,cruising_id,
                anale,orale,masturbazione,gruppo,cruising,sostanze,eiaculazione,droghe_offerte,overdose,mia_iniz,gli_piacque,
                voto,video,audio,lui_succhia,io_scopo,io_succhio,lui_scopa,bb,record,lube,workflowy,libido,dom,dolore,dove_sborra,
                chiacchiere,kink,viene_sega,notes,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,1,1,1,1,1,1,1,0,0,?,1,?,?,?,1,?,1,?,?,1,1,?,1,?,0,?,1,1,?,?,?,?)""",
                id,at,at+3600000,people[if(i<2)1 else 2].canonicalId,places[2+i/2].canonicalId,sessions[1+i/2],
                if (i<2) "Friday night" else "Weekend away", if (i<2) "Dinner party" else "Summer guests",
                if (i<2) "Waterfront" else "Terrace",active,if(i%2==0)8 else 9,
                "https://example.org/private/$i/video","https://example.org/private/$i/audio",
                active,1-active,active,"https://example.org/notes/$i",active,if(i%2==0)"Outside" else "Condom",1-active,note,at,at+3600000)
            transient(HubEntityRef("sesso","encounter",id),note,pair(i,"weekend","nightout","travel","private"))
        }
    }

    private fun notifications() {
        NotificationsHistory.query(context,"",null,null,null,null,2)
        val profile=DatabaseProfiles.activeProfileId(context)
        SQLiteDatabase.openDatabase(File(context.noBackupFilesDir,"notifications.sqlite").path,null,SQLiteDatabase.OPEN_READWRITE).use { archive ->
            check(archive.rawQuery("SELECT count(*) FROM events",null).use { it.moveToFirst() && it.getInt(0)==0 })
            fun asset(bytes: ByteArray): String {
                val digest = HubPhotoMediaStore.sha256(bytes)
                archive.execSQL("INSERT OR IGNORE INTO visual_assets(hash,data,bytes,width,height) VALUES(?,?,?,96,96)",
                    arrayOf<Any?>(digest, bytes, bytes.size))
                return digest
            }
            val appIcons = listOf(asset(tile("✈", 2)), asset(tile("💬", 0)))
            val avatars = portraits.map(::asset)
            val groups = listOf("🌱", "🚲", "🍽", "📚").mapIndexed { i, icon -> asset(tile(icon, i)) }
            val rooms = listOf("Harbour gardens","Weekend riders","Studio lunch","Copenhagen books")
            val texts=listOf("Bring the sketches to Nordhavn at 17:30.", "Meet at Nordhavn before the ride?",
                "Lunch at the studio after the review.", "I saved your seat for the reading.",
                "The revised sketches are on the table.", "Let's ride to the harbour tomorrow.",
                "Can you bring rye bread for lunch?", "Our next reading starts at 18:00.")
            repeat(8) { offset ->
                val i=7-offset
                val j=i%4
                val at = now-if(i<4) (i+1)*3600000L else day*(i+4L)
                val date=Instant.ofEpochMilli(at).toString()
                val packageName=if (j%2==0) "org.telegram.messenger" else "com.whatsapp"
                val index = if (j<2) 0 else j-1
                val who=names[index]
                val room=rooms[j]
                val message=texts[i]
                val shortcut="group-$j"
                val sender="person-$index"
                val notificationKey="delivery-$i"
                val title="$who · $room"
                val appScope=key(packageName,"0")
                val thread=key(appScope,"thread","shortcut:$shortcut")
                val identity=key(appScope,"sender",sender)
                val content=JSONObject().put("package",packageName).put("key",notificationKey).put("user","0")
                    .put("captured",date).put("posted",date).put("channel","group-${j%2}").put("channelName","Group messages")
                    .put("category","msg").put("messaging",true).put("shortcut",shortcut).put("title",title).put("text",message)
                    .put("bigText",message).put("lines",JSONArray().put(message)).put("conversationTitle",room).put("isGroup",true)
                    .put("messages",JSONArray().put(JSONObject().put("sender",JSONObject().put("name",who).put("key",sender))
                        .put("text",message).put("timestamp",date).put("mime", if(j%2==0)"image/jpeg" else "application/pdf")))
                content.put("visuals", JSONObject().put("app", appIcons[j % 2]).put("avatar", groups[j])
                    .put("sender:${key(sender, "", who)}", avatars[index]))
                val id=offset+1
                archive.execSQL("INSERT INTO events(id,kind,package,nkey,captured,payload) VALUES(?,'POSTED',?,?,?,?)",
                    arrayOf<Any?>(id,packageName,notificationKey,date,content.toString()))
                archive.execSQL("INSERT INTO event_search(docid,content) VALUES(?,?)",arrayOf<Any?>(id,"$title\n$message"))
                archive.execSQL("INSERT OR IGNORE INTO people_mappings(profile,person,target_kind,target) VALUES(?,?,'identity',?)",
                    arrayOf<Any?>(profile,people[index].canonicalId,identity))
                val labels=pair(i,"studio","planning","friends","books")
                transient(HubEntityRef("notifications","event",id.toString()),title,labels)
                transient(HubEntityRef("notifications","message",id.toString()),message,labels)
                if(i<4) transient(HubEntityRef("notifications","conversation",thread),room,labels)
            }
        }
    }

    private fun validate() {
        check(long("""SELECT count(*) FROM substances s WHERE stock_unit=dose_unit AND dose_unit='mg'
            AND stock_current=(SELECT sum(a.delta) FROM stock_adjustments a WHERE a.substance_id=s.id)
                +(SELECT sum(i.applied_stock_delta) FROM intake_events i WHERE i.substance_id=s.id)
            AND 2=(SELECT count(*) FROM intake_events i WHERE i.substance_id=s.id
                AND i.dose_unit=s.stock_unit AND i.applied_stock_delta=-i.dose*i.quantity)""")==4L)
        check(long("""SELECT count(*) FROM (SELECT a.target_binding_id FROM hub_tag_assignments a JOIN hub_tags t ON t.id=a.tag_id
            WHERE t.kind='FREE' AND a.provenance='manual' GROUP BY a.target_binding_id HAVING count(DISTINCT t.id)<2)""")==0L)
        val needed = mapOf(
            "people/person" to 4, "places/place" to 4, "soldi/account" to 2, "soldi/macro" to 1,
            "soldi/recurrence" to 4, "soldi/transaction" to 8, "timer/session" to 4, "timer/quick_event_entry" to 4,
            "timer/quick_event_template" to 2, "timer/quick_event_macro" to 2, "since_when/counter" to 8,
            "substances/substance" to 4, "substances/intake" to 8, "substances/prescription" to 2,
            "substances/macro" to 2, "substances/interaction_rule" to 4,
        )
        check(assigned.groupingBy { "${it.moduleId}/${it.entityKind}" }.eachCount() == needed)
        val frequencies = mutableMapOf<String,Int>()
        val extra = linkedSetOf<HubEntityRef>()
        for (n in 0 until previewOnly.length()) {
            val row=previewOnly.getJSONObject(n)
            val labels=row.getJSONArray("tags")
            val ref = HubEntityRef(row.getString("module"), row.getString("kind"), row.getString("id"))
            check(extra.add(ref) && ref !in assigned)
            check((0 until labels.length()).map(labels::getString).toSet().size >= 2)
            val group = if (ref.moduleId == "shipments") "parcel" else ref.entityKind
            for (j in 0 until labels.length()) {
                val id = "${ref.moduleId}/$group/${labels.getString(j)}"
                frequencies[id]=(frequencies[id] ?: 0)+1
            }
        }
        check(frequencies.values.all { it >= 2 })
        check(extra.groupingBy { "${it.moduleId}/${it.entityKind}" }.eachCount() == mapOf(
            "places/visit" to 8, "places/attempt" to 8, "places/trip" to 4,
            "soldi/line_item" to 17, "soldi/card" to 4, "shipments/order" to 2, "shipments/shipment" to 4,
            "substances/stock" to 4, "sesso/encounter" to 4, "notifications/event" to 8,
            "notifications/message" to 8, "notifications/conversation" to 4, "notifications/reminder" to 8,
        ))

        check(long("SELECT count(*) FROM finance_transactions")==8L)
        check(long("SELECT count(*) FROM finance_line_items")==17L)
        check(long("SELECT count(*) FROM finance_attachments WHERE kind='PHOTO_URI'")==8L)
        check(long("""SELECT count(*) FROM finance_line_items l JOIN finance_attachments a ON a.transactionId=l.transactionId
            AND a.kind='PHOTO_ITEM:' || l.uuid""")==17L)
        check(FinanceAttachmentBackup.savedAttachmentSources(sql).size == 25)
        check(long("SELECT count(*) FROM people_photos")==4L)
        check(long("SELECT count(*) FROM contact_messaging_links")==4L)
        check(long("SELECT count(*) FROM contact_initiatives")==8L)
        check(long("SELECT count(*) FROM places WHERE photo_uri IS NOT NULL")==4L)
        check(long("SELECT count(*) FROM place_events")==16L)
        check(long("SELECT count(*) FROM route_distance_cache")==4L)
        check(long("""SELECT count(*) FROM (SELECT t.id FROM finance_transactions t LEFT JOIN finance_line_items l ON l.transactionId=t.id
            GROUP BY t.id HAVING count(DISTINCT l.productId)<2 OR round(sum(l.unitPrice*l.quantity)*100) != round(abs(t.amount)*100))""")==0L)
        check(long("SELECT count(*) FROM sex_encounters WHERE partner_id IS NOT NULL AND notes IS NOT NULL")==4L)
        check(long("SELECT count(*) FROM contact_fields WHERE custom_definition_id IS NOT NULL")==8L)
        check(long("SELECT count(*) FROM places WHERE address IS NOT NULL")==4L)
        check(sql.query("PRAGMA foreign_key_check").use { !it.moveToFirst() })
        check(long("""SELECT count(*) FROM (SELECT a.tag_id FROM hub_tag_assignments a JOIN hub_tags t ON t.id=a.tag_id
            WHERE t.kind='FREE' AND a.provenance='manual' GROUP BY a.tag_id HAVING count(DISTINCT a.target_binding_id)<2)""")==0L)
    }
}
