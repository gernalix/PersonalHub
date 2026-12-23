package com.gernalix.personalhub.soldi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BankingRawArchiveTest {
    private val account = "0123456789abcdef01234567"
    private val archive = "00112233445566778899aabbccddeeff"
    private val raw = """{"creditor":{"name":"Test \"Buyer\""},"merchant_category_code":"5411","new_unrecognized_metadata":{"nested":[1,true,null]}}"""

    @org.junit.Before fun isolateSyntheticArchiveRows() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        PersonalHubDatabase.get(app).openHelper.writableDatabase.execSQL(
            "DELETE FROM hub_preferences WHERE namespace=? OR namespace LIKE ?",
            arrayOf(BankingRawArchiveCodec.STATE_NAMESPACE, BankingRawArchiveCodec.RECORD_PREFIX + "%"))
    }

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun response(seq: Long, payload: String = raw, archiveId: String = archive) =
        JSONObject().apply {
            put("schema", "personalhub-banking-archive/v1")
            put("archive_id", archiveId)
            put("has_more", false)
            put("next_cursor", seq)
            put("records", JSONArray().put(JSONObject().apply {
                put("seq", seq)
                put("bank", "Revolut")
                put("account_id", account)
                put("kind", "transactions_page")
                put("sha256", hash(payload))
                put("observed_at", "2026-11-11T03:50:00Z")
                put("payload_json", payload)
            }))
        }.toString()

    @Test fun preservesCompleteProviderJsonAsPlainSqliteWithoutNormalization() {
        val page = BankingRawArchiveCodec.parsePage(response(1), 0)
        val value = JSONObject(page.records.single().json)
        assertEquals(raw, value.getString("payload_json"))
        assertTrue(value.getString("payload_json").contains("new_unrecognized_metadata"))
        assertEquals("5411", JSONObject(value.getString("payload_json")).getString("merchant_category_code"))
        assertTrue(page.records.single().namespace.startsWith(BankingRawArchiveCodec.RECORD_PREFIX))
        val app = ApplicationProvider.getApplicationContext<Context>()
        val store = BankingRawArchiveStore(app)
        val dbBefore = PersonalHubDatabase.get(app).openHelper.readableDatabase
        val beforeGeneration = dbBefore.query("SELECT generation FROM hub_generation WHERE id=1").use {
            assertTrue(it.moveToFirst()); it.getLong(0)
        }
        assertEquals(1L, store.save(page))
        val afterGeneration = dbBefore.query("SELECT generation FROM hub_generation WHERE id=1").use {
            assertTrue(it.moveToFirst()); it.getLong(0)
        }
        assertTrue(afterGeneration > beforeGeneration) // auto-export dirty trigger
        assertEquals(1L, store.count())
        assertEquals(1L, store.cursor().seq)
        val db = PersonalHubDatabase.get(app).openHelper.readableDatabase
        val stored = db.query("SELECT json FROM hub_preferences WHERE namespace=?",
            arrayOf(page.records.single().namespace)).use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }
        assertEquals(raw, JSONObject(stored).getString("payload_json"))
        // Re-import cannot overwrite or duplicate the original historical payload.
        store.save(page)
        assertEquals(1L, store.count())
    }

    @Test fun oldCursorBackfillsExactIdsAndAutomaticallyProjectsCards() {
        val store = BankingRawArchiveStore(ApplicationProvider.getApplicationContext())
        val id = "a".repeat(24)
        val entry = JSONObject().put("debtor_account_additional_identification", JSONArray().put(
            JSONObject().put("issuer", "Card").put("identification", "1234")))
            .put("future_field", JSONObject().put("deep", JSONArray().put(JSONObject.NULL).put(true)))
        val payload = JSONObject().put("transactions", JSONArray().put(entry)).toString()
        store.save(BankingRawArchiveCodec.parsePage(response(1, payload), 0))
        assertFalse(store.cursor().identityIndexed)
        var calls = 0
        store.sync { path ->
            calls++
            val page = JSONObject(response(1, payload)).put("identity_index", true)
            if (calls == 1) {
                assertTrue(path.contains("after=1&"))
                page.put("records", JSONArray()).toString()
            } else {
                assertTrue(path.contains("after=0&"))
                page.getJSONArray("records").getJSONObject(0).put("transaction_ids", JSONArray().put(id))
                page.toString()
            }
        }
        assertEquals(2, calls)
        assertEquals(1L, store.count())
        assertTrue(store.cursor().identityIndexed)
        val data = projectBankingArchive(store.records())
        assertEquals(payload, data.responses.single().payload)
        val key = BankCardKey("Revolut", "1234")
        assertEquals(key, data.transactions.getValue("$account:$id").card)
        val local = data.ledgerMetadata(BankingReconciliationState(matchedTransactions = mapOf("$account:$id" to "local-uuid")))
        assertEquals(key, local.getValue("local-uuid").card)
        val card = data.cards(emptyList(), BankingReconciliationState()).single()
        assertEquals(key.id, card.id)
        assertEquals("1234", card.lastFour)
        assertNull(card.number)
        assertEquals(listOf(card), data.cards(listOf(card), BankingReconciliationState()))
    }

    @Test fun loadingArchivedCardsPersistsThemAndPreservesManualEdits() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val store = BankingRawArchiveStore(app)
        val key = BankCardKey("Revolut", "9876")
        val row = JSONObject().put("debtor_account_additional_identification", JSONArray().put(
            JSONObject().put("issuer", "Card").put("identification", key.lastFour)))
        val payload = JSONObject().put("transactions", JSONArray().put(row)).toString()
        store.save(BankingRawArchiveCodec.parsePage(response(1, payload), 0))
        val repository = BankingRepository(app)
        val dao = PersonalHubDatabase.get(app).financeDao()
        dao.deleteCard(key.id)
        try {
            repository.loadArchive()
            val card = requireNotNull(dao.card(key.id))
            assertEquals(key.lastFour, card.lastFour)
            assertNull(card.number)
            dao.putCard(card.copy(name = "My fixture card", manualStatus = "Active"))
            repository.loadArchive()
            assertEquals("My fixture card", dao.card(key.id)?.name)
            assertEquals("Active", dao.card(key.id)?.manualStatus)
        } finally {
            dao.deleteCard(key.id)
        }
    }

    @Test fun detectsLunarMaskedCardOnlyWhenBothProviderFieldsAgree() {
        val lunar = JSONObject().put("creditor", JSONObject().put("name", "Shop **1234"))
            .put("remittance_information", JSONArray().put("Shop **1234"))
        assertEquals(setOf(BankCardKey("Lunar", "1234")), bankCardKeys("Lunar", lunar))
        lunar.put("remittance_information", JSONArray().put("Shop **5678"))
        assertTrue(bankCardKeys("Lunar", lunar).isEmpty())
    }

    @Test fun verifiesDigestAndCursorBeforeSaving() {
        val wrong = JSONObject(response(1)).also {
            it.getJSONArray("records").getJSONObject(0).put("sha256", "0".repeat(64))
        }.toString()
        assertThrows(IllegalArgumentException::class.java) {
            BankingRawArchiveCodec.parsePage(wrong, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BankingRawArchiveCodec.parsePage(response(1), 1)
        }
    }

    @Test fun resumingCursorDownloadsOnlyNewPagesWithoutOverwritingOldData() {
        val store = BankingRawArchiveStore(ApplicationProvider.getApplicationContext())
        val first = BankingRawArchiveCodec.parsePage(response(1), 0)
        store.save(first)
        val second = BankingRawArchiveCodec.parsePage(response(2, """{"new":"field"}"""), 1)
        store.save(second)
        assertEquals(2L, store.count())
        assertEquals(2L, store.cursor().seq)
        assertEquals(archive, store.cursor().archiveId)
    }
    @Test fun equalBodiesForDifferentTransactionsRemainDistinct() {
        fun detail(id: String, seq: Long): BankingRawArchivePage {
            val body = JSONObject(response(seq))
            body.getJSONArray("records").getJSONObject(0).apply {
                put("kind", "transaction_details")
                put("source_transaction_id", id)
            }
            return BankingRawArchiveCodec.parsePage(body.toString(), seq - 1)
        }
        val store = BankingRawArchiveStore(ApplicationProvider.getApplicationContext())
        val a = detail("source-a", 1)
        val b = detail("source-b", 2)
        assertNotEquals(a.records.single().namespace, b.records.single().namespace)
        store.save(a)
        store.save(b)
        store.save(b)
        assertEquals(2L, store.count())
    }

    @Test fun interruptedSyncResumesOnlyAfterCommittedRecords() {
        val store = BankingRawArchiveStore(ApplicationProvider.getApplicationContext())
        var requests = 0
        assertThrows(java.io.IOException::class.java) {
            store.sync { path ->
                requests++
                if (requests == 2) {
                    assertTrue(path.contains("after=1&"))
                    throw java.io.IOException("fixture interruption")
                }
                JSONObject(response(1)).put("has_more", true).toString()
            }
        }
        assertEquals(1L, store.cursor().seq)
        assertEquals(1L, store.count())
        store.sync { path ->
            assertTrue(path.contains("after=1&"))
            response(2, """{"resumed":true}""")
        }
        assertEquals(2L, store.count())
        assertEquals(2L, store.cursor().seq)
    }

    @Test fun archiveRebuildRestartsAtZeroWithoutDeletingPriorRecords() {
        val store = BankingRawArchiveStore(ApplicationProvider.getApplicationContext())
        store.save(BankingRawArchiveCodec.parsePage(response(10), 0))
        val replacement = "ffeeddccbbaa99887766554433221100"
        var calls = 0
        store.sync { path ->
            calls++
            if (calls == 1) {
                assertTrue(path.contains("after=10&"))
                JSONObject(response(10, archiveId = replacement)).put("records", JSONArray()).toString()
            } else {
                assertTrue(path.contains("after=0&"))
                response(1, """{"replacement":true}""", replacement)
            }
        }
        assertEquals(2, calls)
        assertEquals(2L, store.count())
        assertEquals(replacement, store.cursor().archiveId)
        assertEquals(1L, store.cursor().seq)
    }

    @Test fun unstableArchiveIdentityIsBoundedWithoutAdvancingCursor() {
        val store = BankingRawArchiveStore(ApplicationProvider.getApplicationContext())
        store.save(BankingRawArchiveCodec.parsePage(response(10), 0))
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            store.sync {
                calls++
                response(11, archiveId = calls.toString(16).padStart(32, '0'))
            }
        }
        assertEquals(4, calls)
        assertEquals(10L, store.cursor().seq)
        assertEquals(1L, store.count())
    }

    @Test fun concurrentSyncsShareOneCursorWriter() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val store = BankingRawArchiveStore(app)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val first = Thread {
            try {
                store.sync {
                    entered.countDown()
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    response(1)
                }
            } catch (error: Throwable) { failure.set(error) }
        }
        first.start()
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread {
            try {
                BankingRawArchiveStore(app).sync { path ->
                    assertTrue(path.contains("after=1&"))
                    response(2, """{"concurrent":true}""")
                }
            } catch (error: Throwable) { failure.set(error) }
        }
        second.start()
        release.countDown()
        first.join(15000)
        second.join(15000)
        assertFalse(first.isAlive || second.isAlive)
        failure.get()?.let { throw AssertionError(it) }
        assertEquals(2L, store.cursor().seq)
        assertEquals(2L, store.count())
    }

}
