package com.gernalix.personalhub.bridge

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DataBridgeDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keyPair by lazy { KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair() }
    private val publicKey get() = keyPair.public as ECPublicKey

    private fun guard() {
        check(context.packageName == "com.gernalix.personalhub.qa10412" && Build.DEVICE == "akita")
        val startup = DatabaseStartupGate.status(context)
        if (!startup.ready) {
            PersonalHubDatabase.get(context).openHelper.writableDatabase
            DatabaseVault.validate(context, context.getDatabasePath(PersonalHubDatabase.DB_NAME))
            error(startup.reason ?: "QA database startup did not complete")
        }
    }

    private fun objectOf(vararg entries: Pair<String, Any>): JSONObject = JSONObject(mapOf(*entries))
    private fun id() = UUID.randomUUID().toString()
    private fun grant(write: Boolean = true) = BridgeGrant(DatabaseProfiles.activeProfileId(context), publicKey, write)

    private suspend fun call(command: String, vararg fields: Pair<String, Any>, write: Boolean = true): Any {
        val request = objectOf("cmd" to command, *fields)
        val raw = request.toString().toByteArray()
        return BridgeOperations.execute(context, grant(write), BridgeProtocol.parse(raw), raw)
    }

    private suspend fun search(entity: String, q: String) =
        call("search", "entity" to entity, "q" to q) as JSONArray

    private suspend fun read(entity: String, key: String) =
        call("read", "entity" to entity, "key" to key) as JSONObject

    private suspend fun change(command: String, id: String, vararg changes: JSONObject) =
        call(command, "id" to id, "changes" to JSONArray(changes.toList())) as JSONObject

    private suspend fun demandError(code: String, block: suspend () -> Any) {
        try {
            block()
            fail("Expected bridge error: $code")
        } catch (error: BridgeFailure) {
            assertEquals(code, error.code)
        }
    }

    @Test
    fun authStrictPayloadAndRevocation() = runBlocking {
        guard()
        val key = Base64.getEncoder().encodeToString(publicKey.encoded)
        val challenge = ByteArray(32) { 1 }
        val body = """{"cmd":"status"}""".toByteArray()
        val proof = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update("PersonalHub Data Bridge v1\u0000".toByteArray())
            update(challenge)
            update(body)
            sign()
        }
        try {
            BridgeAuthorization.revoke(context)
            demandError("disabled") { BridgeAuthorization.withGrant(context) { it } }
            BridgeAuthorization.authorize(context, key, write = false)
            assertFalse(BridgeAuthorization.withGrant(context) { it.write })
            assertTrue(BridgeProtocol.verifies(publicKey, challenge, body, proof))
            assertFalse(BridgeProtocol.verifies(publicKey, ByteArray(32), body, proof))
            assertFalse(BridgeProtocol.verifies(publicKey, challenge, """{"cmd":"undo"}""".toByteArray(), proof))
            demandError("invalid_request") { BridgeProtocol.parse("""{"cmd":"status","cmd":"undo"}""".toByteArray()) }
            demandError("invalid_request") { BridgeProtocol.parse("""{"cmd":"status","x":0.1}""".toByteArray()) }
            demandError("invalid_request") { call("search", "entity" to "contacts", "where" to "1=1") }
            demandError("unsupported_entity") { call("search", "entity" to "contacts;DROP TABLE contacts") }
            demandError("write_denied") { call("apply", write = false) }
            BridgeAuthorization.changeWrite(context, true)
            assertTrue(BridgeAuthorization.withGrant(context) { it.write })
            BridgeAuthorization.revoke(context)
            demandError("disabled") { BridgeAuthorization.withGrant(context) { it } }
        } finally {
            BridgeAuthorization.revoke(context)
        }
    }

    @Test
    fun atomicPeopleHistoryAndConcurrentRetry() = runBlocking {
        guard()
        val name = "Synthetic bridge " + id()
        val create = objectOf("action" to "people.create", "name" to name)
        val operation = id()
        assertTrue(change("preview", operation, create).getBoolean("preview"))
        assertEquals(0, search("contacts", name).length())
        demandError("unsupported_action") {
            change("apply", id(), create, objectOf("action" to "unregistered"))
        }
        assertEquals(0, search("contacts", name).length())

        val duplicates = coroutineScope { List(2) { async { change("apply", operation, create) } }.awaitAll() }
        assertEquals(1, duplicates.count { it.optBoolean("duplicate") })
        assertEquals(1, search("contacts", name).length())
        assertTrue((call("verify", "id" to operation) as JSONObject).getBoolean("verified"))
        assertEquals("automation", (call("receipt", "id" to operation) as JSONObject).getString("actor"))
        demandError("id_conflict") { change("apply", operation, objectOf("action" to "people.create", "name" to "another fixture")) }

        val contact = search("contacts", name).getJSONObject(0)
        val key = contact.getString("public_id")
        val save = objectOf("action" to "people.save_local_field", "key" to key,
            "revision" to contact.getString("revision"), "title" to name, "value" to "alpha")
        val addField = id()
        assertTrue(change("apply", addField, save).getBoolean("verified"))
        demandError("stale") { change("apply", id(), save) }

        val definition = search("contact_custom_field_definitions", name).getJSONObject(0)
        val revision = read("contacts", key).getJSONObject("record").getString("revision")
        val deleteField = id()
        val delete = objectOf("action" to "people.delete_local_field", "key" to key,
            "revision" to revision, "definition" to definition.getString("id"))
        assertTrue(change("apply", deleteField, delete).getBoolean("verified"))
        assertEquals(0, search("contact_custom_field_definitions", name).length())
        for (original in listOf(deleteField, addField, operation)) {
            val undo = id()
            assertTrue((call("undo", "id" to undo, "operation" to original) as JSONObject).getBoolean("verified"))
            assertTrue((call("undo", "id" to undo, "operation" to original) as JSONObject).getBoolean("duplicate"))
        }
        assertEquals(0, search("contacts", name).length())
    }

    @Test
    fun repairsFinanceAndClosedTimerInOneTransaction() = runBlocking {
        guard()
        val database = PersonalHubDatabase.get(context)
        val finance = FinanceCapsule(database)
        val account = finance.saveAccount(FinanceAccount(id = id(), name = "Bridge fixture", currency = "DKK"))
        val now = System.currentTimeMillis()
        val uuid = id()
        val financeId = finance.saveTransaction(TransactionDraft(title = "Bridge fixture", amount = "-10",
            currency = "DKK", accountId = account, occurredAt = Instant.ofEpochMilli(now).toString(), transactionUuid = uuid))
        val sessionId = now
        val session = id()
        database.openHelper.writableDatabase.execSQL("""INSERT INTO sessions(id,title,start_ms,end_ms,created_at_ms,updated_at_ms,canonical_id)
            VALUES(?,'Bridge fixture',?,?,?,?,?)""", arrayOf<Any>(sessionId, now - 60_000, now - 20_000, now, now, session))
        val amount = objectOf("action" to "finance.set_amount", "key" to uuid,
            "revision" to read("finance_transactions", uuid).getJSONObject("record").getString("revision"), "amount" to "-11")
        val clock = objectOf("action" to "timer.set_closed_times", "key" to session,
            "revision" to read("sessions", session).getJSONObject("record").getString("revision"),
            "start_ms" to now - 70_000, "end_ms" to now - 25_000)
        val operation = id()
        assertTrue(change("preview", operation, amount, clock).getBoolean("preview"))
        assertEquals("-10", database.financeDao().transaction(financeId)?.amount)
        assertTrue(change("apply", operation, amount, clock).getBoolean("verified"))
        assertEquals("-11", database.financeDao().transaction(financeId)?.amount)
        assertEquals(now - 25_000, read("sessions", session).getJSONObject("record").getLong("end_ms"))
        assertTrue((call("undo", "id" to id(), "operation" to operation) as JSONObject).getBoolean("verified"))
        assertEquals("-10", database.financeDao().transaction(financeId)?.amount)
        assertEquals(now - 20_000, read("sessions", session).getJSONObject("record").getLong("end_ms"))
    }

    @Test
    fun mergesFixturePlacesWithDurableBackup() = runBlocking {
        guard()
        val dao = PersonalHubDatabase.get(context).placeDao()
        val target = PlaceEntity(nickname = "Bridge place primary " + id())
        val source = PlaceEntity(nickname = "Bridge place duplicate " + id())
        dao.upsertPlace(target)
        dao.upsertPlace(source)
        val targetRow = read("places", target.uuid)
        val merge = objectOf("action" to "places.merge", "key" to target.uuid, "source" to source.uuid,
            "revision" to targetRow.getJSONObject("record").getString("revision"),
            "source_revision" to read("places", source.uuid).getJSONObject("record").getString("revision"),
            "graph_revision" to targetRow.getLong("graph_revision"))
        val operation = id()
        assertTrue(change("preview", operation, merge).getBoolean("preview"))
        assertTrue(dao.getPlace(source.uuid) != null)
        val result = change("apply", operation, merge)
        assertTrue(result.getBoolean("verified"))
        assertFalse(result.getBoolean("undo_supported"))
        assertTrue(context.noBackupFilesDir.resolve(result.getString("pre_merge_backup")).isFile)
        assertTrue(dao.getPlace(source.uuid) == null)
        assertTrue(dao.getPlace(target.uuid) != null)
    }
}
