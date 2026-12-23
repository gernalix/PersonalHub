package com.gernalix.personalhub.shipments

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceLineItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTitle
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistory
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryCommitMeta
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShipmentsTest {
    @Before
    @After
    fun resetSyntheticDatabase() {
        PersonalHubDatabase.closeInstance()
        ApplicationProvider.getApplicationContext<Context>().deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    private val now = Instant.parse("2026-11-24T09:00:00Z")
    private val date = LocalDate.parse("2026-11-27")
    private val zone = ZoneId.of("Europe/Copenhagen")
    private val json = """
        {"format":1,"id":"shop.parcel","version":1,"carrier":"GLS","senders":["parcel@shop.example"],
         "subjects":["Pacco pronto"],"statuses":[{"status":"PICKUP","phrases":["Pacco pronto"]}],
         "captures":[{"field":"TRACKING","labels":["Tracking number"],"class":"TOKEN","min":6,"max":30}]}
    """.trimIndent()
    private val mail = ShipmentMail("Notifiche <notify@dao.as>", "Din pakke er klar til afhentning",
        """
        Pakkenummer: 123456789
        Pakkeshop: Butik · Eksempelvej 12
        Ordrenummer: DK-1
        Afhent senest: 27.11.2026
        Hentekode: 8654
        """.trimIndent(), "dao.as", now)

    @Test fun packRoundTripsAndActivationRejectsDowngradesAndCollisions() {
        val pack = decodePack(json)
        assertEquals(pack, decodePack(pack.encode().toString()))
        assertEquals(1, ShipmentsState().activate(pack).activate(pack.copy(version = 2)).packs.size)
        val installed = ShipmentsState().activate(pack)
        assertThrows(IllegalArgumentException::class.java) { installed.activate(pack) }
        assertThrows(IllegalArgumentException::class.java) { installed.activate(pack.copy(id = "shop.second")) }
        val pasted = requireNotNull(previewMail("From: parcel@shop.example\nSubject: Pacco pronto\n\nTracking number: GLS123456"))
        assertNull(parseShipment(pasted, installed.packs))
        assertEquals(ShipmentStatus.PICKUP, parseShipment(pasted, installed.packs, preview = true)?.status)
    }

    @Test fun importDecodesBoundedStrictUtf8FromTheDocumentStream() {
        assertEquals(decodePack(json), readParserPack(json.byteInputStream()))
        val exact = json.padEnd(MAX_PACK_BYTES, ' ')
        assertEquals(decodePack(json), readParserPack(exact.byteInputStream()))
        assertThrows(IllegalArgumentException::class.java) { readParserPack("$exact ".byteInputStream()) }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            readParserPack((json.toByteArray() + byteArrayOf(0xc3.toByte())).inputStream())
        }
    }

    @Test fun invalidPackSyntaxUnsafeRulesAndLimitsAreRejected() {
        listOf(
            json.replace("\"format\":1", "\"format\":1,\"format\":1"),
            json.replace("\"max\":30", "\"max\":30,\"regex\":\"(a+)+$\""),
            json.replace("\"max\":30", "\"max\":30000"),
            json.replace("\"version\":1", "\"version\":1.0"),
            json.replace("parcel@shop.example", "*.shop.example"),
            json.replace("\"format\"", "format"),
            "$json {}",
            " ".repeat(MAX_PACK_BYTES) + json,
        ).forEach { assertTrue(runCatching { decodePack(it) }.isFailure) }
    }

    @Test fun builtInParsersUseExplicitStatusAndRejectUnauthorizedOrConflictingData() {
        Carrier.entries.filter { it != Carrier.OTHER }.forEach { carrier ->
            val domain = carrier.domains.first()
            val parsed = requireNotNull(parseShipment(mail.copy(from = "notice@$domain", authenticatedDomain = domain), emptyList()))
            assertEquals(carrier, parsed.carrier)
            assertEquals(ShipmentStatus.PICKUP, parsed.status)
            assertEquals("123456789", parsed.tracking)
            assertEquals(date, parsed.deadline)
            assertEquals("8654", parsed.pickupCode)
        }
        assertNull(parseShipment(mail.copy(authenticatedDomain = "other.example"), emptyList()))
        assertNull(parseShipment(mail.copy(from = "notify@dao.as.other.example"), emptyList()))
        assertNull(parseShipment(mail.copy(text = mail.text + "\nPakkenummer: 987654321"), emptyList()))
        assertNull(parseShipment(mail.copy(text = mail.text + "\nDin pakke er leveret"), emptyList())?.status)
        val negation = mail.copy(subject = "Din pakke er ikke klar til afhentning")
        assertNull(requireNotNull(parseShipment(negation, emptyList())).status)
        assertNull(parseShipmentDate("31/02/2026"))
    }

    @Test fun structuredParcelAllowsOnlyOfficialHttpsAndDoesNotInventStatus() {
        val structured = JSONObject().put("@type", "ParcelDelivery").put("trackingNumber", "123456789")
            .put("expectedArrivalUntil", "2026-11-27").put("trackingUrl", "https://dao.as/find-din-pakke/")
        val source = mail.copy(subject = "Forsendelse", text = "", parcel = structured)
        val result = requireNotNull(parseShipment(source, emptyList()))
        assertNull(result.status)
        assertEquals(date, result.eta)
        assertEquals("https://dao.as/find-din-pakke/", result.link)
        assertNull(parseShipment(source.copy(parcel = structured.put("trackingUrl", "https://dao.as.bad.example/x")), emptyList())?.link)
        listOf("file:///secret", "intent://foo", "https://dao.as@bad.example/x", "https://bad.example:444/x",
            "https://bad.example/a b", "http://dao.as").forEach { assertNull(safeTrackingLink(it)) }
    }

    @Test fun emailIngestIsIdempotentAndPreservesOriginalAndManualHistory() {
        val parsed = requireNotNull(parseShipment(mail, emptyList()))
        val first = MailUpdate("first", now, parsed)
        val duplicate = MailUpdate("second", now.plusSeconds(1), parsed)
        val initial = ShipmentsState().ingest(listOf(first, duplicate, first), emptySet()) { "saved-place" }
        val shipment = initial.shipments.single()
        assertEquals("saved-place", shipment.placeId)
        assertEquals(initial.orders.single().id, shipment.orderId)
        assertEquals(setOf("first", "second"), shipment.events.single().messageKeys)
        assertEquals(initial, initial.ingest(listOf(duplicate, first), emptySet()) { error("already linked") })
        val old = MailUpdate("old", now.minusSeconds(60), parsed.copy(status = ShipmentStatus.ARRIVING))
        val withHistory = initial.ingest(listOf(old), emptySet()) { null }
        assertEquals(ShipmentStatus.PICKUP, withHistory.shipments.single().status)
        assertEquals(2, withHistory.shipments.single().events.size)
        val manuallyReturned = withHistory.saveShipment(withHistory.shipments.single().copy(status = ShipmentStatus.RETURNED),
            withHistory.shipments.single(), now.plusSeconds(61))
        val later = MailUpdate("later", now.plusSeconds(120), parsed.copy(status = ShipmentStatus.DELIVERED))
        val archived = manuallyReturned.ingest(listOf(later), emptySet()) { null }
        assertEquals(ShipmentStatus.RETURNED, archived.shipments.single().status)
        assertEquals(4, archived.shipments.single().events.size)
        assertTrue(shipmentReminders(archived, now, zone).isEmpty())
        assertTrue(archived.deleteShipment(shipment.id).ingest(listOf(later), emptySet()) { null }.shipments.isEmpty())
    }

    @Test fun matchingOrderWithoutTrackingOnlyUpdatesOneExistingParcel() {
        val parsed = requireNotNull(parseShipment(mail, emptyList()))
        val original = ShipmentsState().ingest(listOf(MailUpdate("a", now, parsed)), emptySet()) { null }
        val update = MailUpdate("b", now.plusSeconds(1), parsed.copy(tracking = null, status = ShipmentStatus.DELIVERED))
        assertEquals(ShipmentStatus.DELIVERED, original.ingest(listOf(update), emptySet()) { null }.shipments.single().status)
        val second = MailUpdate("c", now.plusSeconds(2), parsed.copy(tracking = "123456780"))
        val multiple = original.ingest(listOf(second), emptySet()) { null }
        assertEquals(2, multiple.shipments.size)
        assertEquals(multiple, multiple.ingest(listOf(update), emptySet()) { null })
        val order = original.orders.single()
        val draft = Shipment(title = "Pacco senza tracking", carrier = Carrier.DAO, orderId = order.id)
        val manual = ShipmentsState(orders = listOf(order)).saveShipment(draft, null, now)
        assertEquals(ShipmentStatus.DELIVERED, manual.ingest(listOf(update), emptySet()) { null }.shipments.single().status)
        val wrongSender = update.copy(result = update.result.copy(sender = "another@dao.as"))
        assertEquals(original, original.ingest(listOf(wrongSender), emptySet()) { null })
    }

    @Test fun manualCrudKeepsOrdersIndependentAndRejectsTrackingDuplicates() {
        val order = ShipmentOrder(title = "Ordine", payments = setOf("payment1", "payment2"), products = setOf("product"))
        val draft = Shipment(title = "Pacco", tracking = setOf("M12345"), orderId = order.id,
            placeId = "place", eta = date, status = ShipmentStatus.OUT_FOR_DELIVERY)
        val state = ShipmentsState(orders = listOf(order)).saveShipment(draft, null, now)
        assertEquals(order.payments, state.orders.single().payments)
        assertEquals("place", state.shipments.single().placeId)
        assertEquals("Delivery scheduled today", shipmentReminders(state, now, zone).single().title)
        assertThrows(IllegalArgumentException::class.java) { state.saveShipment(draft.copy(id = "duplicate"), null, now) }
        assertThrows(IllegalArgumentException::class.java) { state.saveShipment(draft.copy(title = "Stale"), null, now) }
        assertNull(state.deleteOrder(order.id).shipments.single().orderId)
        assertEquals(1, state.deleteShipment(draft.id).orders.size)
    }

    @Test fun storeResolvesNativeLinksAndOnlyWritesTheShipmentAggregate() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = PersonalHubDatabase.get(context)
        val profile = DatabaseProfiles.activeProfileId(context)
        val finance = db.financeDao()
        val account = FinanceAccount(name = "QA wallet", currency = "DKK")
        finance.add(account)
        val title = finance.add(FinanceTitle(name = "QA purchase"))
        val timestamp = now.toEpochMilli()
        val draft = FinanceTransaction(accountId = account.id, titleId = title, amount = "-60.00", currency = "DKK",
            chainId = null, placeId = null, notes = "", occurredAt = timestamp, createdAt = timestamp, updatedAt = timestamp)
        val transaction = draft.copy(id = finance.add(draft))
        val product = FinanceLineItem(transactionId = transaction.id, name = "QA product", quantity = "1", unitPrice = "60.00")
        finance.add(product)
        val place = PlaceEntity(nickname = "Butik", address = "Eksempelvej 12")
        db.placeDao().upsertPlace(place)

        val store = ShipmentStore(context)
        val order = ShipmentOrder(title = "Ordine QA", payments = setOf(transaction.uuid), products = setOf(product.uuid))
        val parsed = requireNotNull(parseShipment(mail, emptyList()))
        val imported = store.update(profile) { state ->
            state.copy(orders = listOf(order)).ingest(listOf(MailUpdate("key", now, parsed)), emptySet()) { name ->
                store.places().singleOrNull { it.label == name }?.id
            }
        }
        val shipment = imported.shipments.single()
        assertEquals(place.uuid, shipment.placeId)
        assertTrue(store.placeExists(place.uuid))
        val choices = store.financeChoices("no-match", order)
        assertEquals(transaction.uuid, choices.payments.single().id)
        assertEquals(transaction.uuid, choices.products.single().parent)
        assertEquals(product.uuid, store.financeChoices("QA product", null).products.single().id)
        assertTrue(store.linkExists("finance_transactions", transaction.uuid))
        assertTrue(store.linkExists("finance_line_items", product.uuid))
        assertEquals(listOf(order), store.ordersForTransaction(transaction.uuid))
        assertEquals(imported, ShipmentStore(context).read())
        assertThrows(IllegalArgumentException::class.java) { store.update("different-profile") { ShipmentsState() } }
        assertEquals(imported, store.read())
        assertEquals(transaction, finance.transactionByUuid(transaction.uuid))
        assertEquals(account, finance.account(account.id))
    }

    @Test fun storeSerializesConcurrentEditsAndKeepsTheAggregateOnFailedPublication() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = PersonalHubDatabase.get(context)
        val profile = DatabaseProfiles.activeProfileId(context)
        val store = ShipmentStore(context)
        val orders = listOf(ShipmentOrder(title = "Synthetic first"), ShipmentOrder(title = "Synthetic second"))
        val bothReady = CyclicBarrier(2)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val writes = orders.map { order ->
                workers.submit {
                    bothReady.await(10, TimeUnit.SECONDS)
                    store.update(profile) { it.copy(orders = it.orders + order) }
                }
            }
            writes.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }

        val saved = store.read()
        assertEquals(orders.toSet(), saved.orders.toSet())
        val sql = database.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER fail_synthetic_shipment_publication BEFORE INSERT ON hub_preferences
            WHEN NEW.namespace='shipments.v1' BEGIN SELECT RAISE(ABORT,'synthetic publication failure'); END""")
        try {
            assertThrows(SQLiteConstraintException::class.java) {
                store.update(profile) { it.copy(orders = emptyList()) }
            }
            assertEquals(saved, ShipmentStore(context).read())
        } finally {
            sql.execSQL("DROP TRIGGER fail_synthetic_shipment_publication")
        }
    }

    @Test fun storeDeletionKeepsSiblingAndArchivesOnlyThePreferenceAggregate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = PersonalHubDatabase.get(context)
        val profile = DatabaseProfiles.activeProfileId(context)
        val sql = database.openHelper.writableDatabase
        GitDataTracking.install(sql, enqueueAll = false)
        val store = ShipmentStore(context)
        val first = ShipmentOrder(title = "Synthetic deleted")
        val sibling = ShipmentOrder(title = "Synthetic preserved")
        store.update(profile) { it.copy(orders = listOf(first, sibling)) }
        store.update(profile) { it.deleteOrder(first.id) }
        store.update(profile) { it.deleteOrder(first.id) }
        assertEquals(listOf(sibling), ShipmentStore(context).read().orders)
        val journal = GitDataTracking.events(sql).filter { it.table == "hub_preferences" }
        assertTrue(journal.isNotEmpty())
        GitHistoryStore.indexCommitted(sql, journal, journal.map {
            GitHistoryCommitMeta(it.id, "synthetic.jsonl", "json")
        }, "synthetic")
        for (entry in journal) {
            val group = HistoryQueryCapsule.page(sql, HistoryQueryCapsule.Filter(eventId = entry.id)).groups.single()
            assertEquals("git", group.source)
            assertEquals("hub", group.module)
            val preview = GitHistory.previewRevert(context, entry.id)
            assertFalse(preview.safe)
            assertTrue(requireNotNull(preview.blockingReason).contains("reminder receipts"))
        }
        assertTrue(HistoryQueryCapsule.page(sql, HistoryQueryCapsule.Filter(modules = setOf("shipments"))).groups.isEmpty())
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun restoredAggregateReconcilesAnActiveReminderWithoutReposting() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(app)
        val original = dueShipmentState()
        val key = shipmentReminders(original, Instant.now(), zone).single().key
        val store = ShipmentStore(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        store.update(profile) { original }
        assertTrue(ShipmentAlarms.reconcile(app, profile, deliver = true))
        val posted = manager.activeNotifications.single().notification
        store.update(profile) { original }
        PersonalHubDatabase.closeInstance()

        assertTrue(ShipmentAlarms.reconcile(app, profile, deliver = true))
        assertEquals(setOf(key), store.read().notified)
        assertTrue(store.read().attemptedReminders.isEmpty())
        assertSame(posted, manager.activeNotifications.single().notification)
    }

    @Test fun onlyAValidOccurrenceWithExactAndroidIdentityConfirmsAReceipt() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(app)
        val original = dueShipmentState()
        val key = shipmentReminders(original, Instant.now(), zone).single().key
        val store = ShipmentStore(app)
        val uncertain = original.copy(attemptedReminders = setOf(key))
        store.update(profile) { uncertain }
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = "personalhub.shipments"
        fun post(tag: String, id: Int, channelId: String) {
            manager.createNotificationChannel(android.app.NotificationChannel(channelId, "Fixture", NotificationManager.IMPORTANCE_DEFAULT))
            manager.notify(tag, id, android.app.Notification.Builder(app, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info).build())
        }
        val tag = "shipment/$profile/$key"
        post("foreign/$key", 1, channel)
        val oldProfileTag = "shipment/other/$key"
        post(oldProfileTag, 1, channel)
        post(tag, 2, channel)
        post(tag, 1, "foreign")
        val obsoleteTag = "shipment/$profile/invalid"
        post(obsoleteTag, 1, channel)

        assertTrue(ShipmentAlarms.reconcile(app, profile, deliver = true))
        assertEquals(uncertain, store.read())
        assertEquals(3, manager.activeNotifications.size)
        assertFalse(manager.activeNotifications.any { it.tag == obsoleteTag || it.tag == oldProfileTag })

        post(tag, 1, channel)
        assertTrue(ShipmentAlarms.reconcile(app, profile, deliver = true))
        assertEquals(setOf(key), store.read().notified)
        assertTrue(store.read().attemptedReminders.isEmpty())
    }

    @Test fun disabledChannelDoesNotConsumeARetryableOccurrence() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(app)
        val store = ShipmentStore(app)
        val original = dueShipmentState()
        val key = shipmentReminders(original, Instant.now(), zone).single().key
        store.update(profile) { original }
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = "personalhub.shipments"
        manager.createNotificationChannel(android.app.NotificationChannel(channel, "Shipments", NotificationManager.IMPORTANCE_NONE))
        ShipmentAlarms.reconcile(app, profile, deliver = true)
        assertEquals(original, store.read())
        assertTrue(manager.activeNotifications.isEmpty())

        org.robolectric.shadows.ShadowNotificationManager.reset()
        assertTrue(ShipmentAlarms.reconcile(app, profile, deliver = true))
        assertEquals(setOf(key), store.read().notified)
        assertEquals(1, manager.activeNotifications.size)
    }

    private fun dueShipmentState(): ShipmentsState {
        val parsed = requireNotNull(parseShipment(mail, emptyList())).copy(deadline = null)
        return ShipmentsState().ingest(
            listOf(MailUpdate("restore", Instant.now().minusSeconds(120), parsed)), emptySet(),
        ) { null }
    }

    @Test fun actualReminderReconciliationKeepsTheReceiptAfterDatabaseReopen() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(app)
        val received = Instant.now().minusSeconds(120)
        val parsed = requireNotNull(parseShipment(mail, emptyList())).copy(deadline = null)
        val original = ShipmentsState().ingest(listOf(MailUpdate("receipt", received, parsed)), emptySet()) { null }
        val reminder = shipmentReminders(original, Instant.now(), zone).single()
        ShipmentStore(app).update(profile) { original }
        val start = CyclicBarrier(2)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val reconciliations = List(2) {
                workers.submit<Boolean> {
                    start.await(5, TimeUnit.SECONDS)
                    ShipmentAlarms.reconcile(app, expectedProfile = profile, deliver = true)
                }
            }
            reconciliations.forEach { assertTrue(it.get(10, TimeUnit.SECONDS)) }
        } finally {
            workers.shutdownNow()
        }
        assertEquals(setOf(reminder.key), ShipmentStore(app).read().notified)
        PersonalHubDatabase.closeInstance()
        repeat(3) { assertTrue(ShipmentAlarms.reconcile(app, expectedProfile = profile, deliver = true)) }
        assertEquals(setOf(reminder.key), ShipmentStore(app).read().notified)
        val manager = app.getSystemService(NotificationManager::class.java)
        val active = manager.activeNotifications.single { it.tag == "shipment/$profile/${reminder.key}" }
        assertEquals(1, active.id)
        val sql = PersonalHubDatabase.get(app).openHelper.writableDatabase
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        fun submitted() = sql.query("SELECT count(*) FROM notification_history WHERE module='shipments' AND event='POST_SUBMITTED'").use {
            assertTrue(it.moveToFirst())
            it.getInt(0)
        }
        while (submitted() == 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(1, submitted())
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun failedReceiptWriteCannotRedispatchADismissedReminderAfterDatabaseReopen() =
        failedReceiptWriteIsRecovered(dismiss = true)

    @Test fun anActiveReminderRepairsTheReceiptWithoutReplacingTheNotification() =
        failedReceiptWriteIsRecovered(dismiss = false)

    private fun failedReceiptWriteIsRecovered(dismiss: Boolean) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(app)
        val reference = Instant.now()
        val parsed = requireNotNull(parseShipment(mail, emptyList())).copy(deadline = null)
        val original = ShipmentsState().ingest(
            listOf(MailUpdate("recovery", reference.minusSeconds(120), parsed)), emptySet(),
        ) { null }
        val reminder = shipmentReminders(original, reference, zone).single()
        val tag = "shipment/$profile/${reminder.key}"
        ShipmentStore(app).update(profile) { original }
        PersonalHubDatabase.get(app).openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER reject_reminder_receipt BEFORE INSERT ON hub_preferences
                WHEN NEW.namespace='shipments.v1' AND instr(NEW.json, '"notified":["')>0
                BEGIN SELECT RAISE(ABORT,'synthetic receipt failure'); END""",
        )
        val failure = assertThrows(SQLiteConstraintException::class.java) {
            ShipmentAlarms.reconcile(app, expectedProfile = profile, deliver = true)
        }
        assertTrue(requireNotNull(failure.message).contains("synthetic receipt failure"))
        val manager = app.getSystemService(NotificationManager::class.java)
        val submitted = manager.activeNotifications.single { it.tag == tag }.notification
        assertTrue(ShipmentStore(app).read().notified.isEmpty())
        assertEquals(setOf(reminder.key), ShipmentStore(app).read().attemptedReminders)
        if (dismiss) manager.cancel(tag, 1)
        PersonalHubDatabase.closeInstance()
        val sql = PersonalHubDatabase.get(app).openHelper.writableDatabase
        sql.execSQL("DROP TRIGGER reject_reminder_receipt")
        repeat(2) { assertTrue(ShipmentAlarms.reconcile(app, expectedProfile = profile, deliver = true)) }
        val recovered = ShipmentStore(app).read()
        if (dismiss) {
            assertFalse(manager.activeNotifications.any { it.tag == tag })
            assertTrue(recovered.notified.isEmpty())
            assertEquals(setOf(reminder.key), recovered.attemptedReminders)
        } else {
            assertSame(submitted, manager.activeNotifications.single { it.tag == tag }.notification)
            assertEquals(setOf(reminder.key), recovered.notified)
            assertTrue(recovered.attemptedReminders.isEmpty())
        }
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun failedAttemptWriteCannotPostAndLegacyStateCanRetry() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(app)
        val reference = Instant.now()
        val parsed = requireNotNull(parseShipment(mail, emptyList())).copy(deadline = null)
        val original = ShipmentsState().ingest(
            listOf(MailUpdate("legacy", reference.minusSeconds(120), parsed)), emptySet(),
        ) { null }
        val reminder = shipmentReminders(original, reference, zone).single()
        val store = ShipmentStore(app)
        store.update(profile) { original }
        val sql = PersonalHubDatabase.get(app).openHelper.writableDatabase
        val legacy = sql.query("SELECT json FROM hub_preferences WHERE namespace='shipments.v1'").use {
            assertTrue(it.moveToFirst())
            JSONObject(it.getString(0)).apply { remove("attemptedReminders") }.toString()
        }
        sql.execSQL("UPDATE hub_preferences SET json=? WHERE namespace='shipments.v1'", arrayOf(legacy))
        assertEquals(original, store.read())
        sql.execSQL("""CREATE TRIGGER reject_reminder_attempt BEFORE INSERT ON hub_preferences
            WHEN NEW.namespace='shipments.v1' AND instr(NEW.json, '"attemptedReminders":["')>0
            BEGIN SELECT RAISE(ABORT,'synthetic attempt failure'); END""")
        val failure = assertThrows(SQLiteConstraintException::class.java) {
            ShipmentAlarms.reconcile(app, expectedProfile = profile, deliver = true)
        }
        assertTrue(requireNotNull(failure.message).contains("synthetic attempt failure"))
        val manager = app.getSystemService(NotificationManager::class.java)
        val tag = "shipment/$profile/${reminder.key}"
        assertFalse(manager.activeNotifications.any { it.tag == tag })
        assertEquals(original, store.read())
        sql.execSQL("DROP TRIGGER reject_reminder_attempt")
        assertTrue(ShipmentAlarms.reconcile(app, expectedProfile = profile, deliver = true))
        assertTrue(manager.activeNotifications.any { it.tag == tag })
        assertEquals(setOf(reminder.key), store.read().notified)
        assertTrue(store.read().attemptedReminders.isEmpty())
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun remindersReconcileDatesNotificationsAndGmailAvailability() {
        val parsed = requireNotNull(parseShipment(mail, emptyList()))
        val input = MailUpdate("fresh", now, parsed)
        val original = ShipmentsState().ingest(listOf(input), emptySet()) { null }
        val reminders = shipmentReminders(original, now, zone)
        assertEquals(3, reminders.size)
        val pickup = reminders.single { it.key.substringAfter('/').startsWith("pickup/") }
        val deadline = date.plusDays(1).atStartOfDay(zone).toInstant()
        assertTrue(reminders.any { it.at == deadline.minusSeconds(48 * 3600) })
        assertTrue(reminders.any { it.at == deadline.minusSeconds(24 * 3600) })
        val notified = original.copy(notified = setOf(pickup.key))
        assertEquals(2, shipmentReminders(notified, now, zone).size)
        val changed = notified.ingest(listOf(input.copy(key = "updated", received = now.plusSeconds(60),
            result = parsed.copy(deadline = date.plusDays(3)))), emptySet()) { null }
        assertEquals(2, shipmentReminders(changed, now, zone).size)
        val trash = original.ingest(emptyList(), setOf("fresh")) { null }
        assertTrue(shipmentReminders(trash, now, zone).isEmpty())
        assertEquals(original, trash.ingest(listOf(input), emptySet()) { null })
    }
}
