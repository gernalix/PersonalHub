package com.gernalix.personalhub.bridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlacesHistoryBridgeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val profile = DatabaseProfiles.activeProfileId(context)
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair().public as ECPublicKey
    private val db get() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    @After fun cleanup() { PersonalHubDatabase.resetForTests() }

    private fun seed(count: Int): List<String> {
        val connection = db
        connection.beginTransaction()
        try {
            val result = List(count) { i ->
                val external = "fixture-$i"
                val id = UUID.nameUUIDFromBytes("GoogleTimeline:v1:place:$external".toByteArray()).toString()
                connection.execSQL("""INSERT INTO places(uuid,nickname,source_app,created_at,updated_at,archived,lat,lon)
                    VALUES(?,'Fixture','Google Timeline',1,1,0,56,12)""", arrayOf(id))
                connection.execSQL("""INSERT INTO place_links(place_uuid,owner_app,owner_type,owner_id,created_at,updated_at)
                    VALUES(?,'Google Timeline','google_place_id',?,1,1)""", arrayOf(id, external))
                connection.execSQL("""INSERT INTO place_geofence_configs(place_uuid,enabled,enter_enabled,exit_enabled,
                    enter_action,exit_action,created_at,updated_at) VALUES(?,1,1,1,'NOTIFY','NOTIFY',1,1)""", arrayOf(id))
                id
            }
            connection.setTransactionSuccessful()
            return result.sorted()
        } finally {
            connection.endTransaction()
        }
    }

    private fun visit(id: String) {
        db.execSQL("""INSERT INTO place_events(event_uuid,session_uuid,place_id,event_type,timestamp,source)
            VALUES('later','later',?,'CHECK_IN',2,'Luoghi')""", arrayOf(id))
    }

    private fun selection(ids: List<String>, batch: String? = null): JSONObject {
        val revisions = ids.joinToString("") { id ->
            val current = checkNotNull(BridgeRead.record(db, "places", id))
            id + ":" + current.getString("revision") + "\n"
        }
        val action = if (batch == null) "places.import_history" else "places.revert_import_history"
        val change = JSONObject().put("action", action).put("keys", JSONArray(ids)).put("profile", profile)
            .put("revision", BridgeProtocol.sha256(revisions.toByteArray()))
        if (batch != null) change.put("batch", batch)
        return JSONObject().put("id", UUID.randomUUID().toString()).put("changes", JSONArray().put(change))
    }

    private suspend fun call(command: String, request: JSONObject, write: Boolean = true): JSONObject {
        val bytes = JSONObject(request.toString()).put("cmd", command).toString().toByteArray()
        return BridgeOperations.execute(context, BridgeGrant(profile, key, write), BridgeProtocol.parse(bytes), bytes) as JSONObject
    }

    private fun count(where: String): Int = db.query("SELECT count(*) FROM $where").use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private suspend fun reject(code: String, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $code")
        } catch (failure: BridgeFailure) {
            assertEquals(code, failure.code)
        }
    }

    @Test fun exactBatchIsRehearsedVerifiedAndReversedWithoutTouchingLaterVisits() = runBlocking {
        val ids = seed(261).take(260)
        val payload = selection(ids)
        val batch = payload.getString("id")
        val preview = call("preview", payload)
        assertEquals(520, preview.getJSONArray("changes").length())
        assertEquals(0, count("places WHERE archived=1"))
        assertEquals(0, count("hub_preferences WHERE namespace LIKE 'places.collection.v1:%'"))
        val applied = call("apply", payload)
        assertTrue(applied.getBoolean("verified"))
        assertFalse(applied.getBoolean("undo_supported"))
        assertEquals(preview.getJSONArray("changes").toString(), applied.getJSONArray("changes").toString())
        DatabaseVault.validate(context, context.noBackupFilesDir.resolve(applied.getString("pre_history_backup")))
        assertEquals(260, count("places WHERE archived=1 AND updated_at=1"))
        assertEquals(1, count("places WHERE archived=0"))
        assertTrue(call("apply", payload).getBoolean("duplicate"))
        assertTrue(call("verify", JSONObject().put("id", batch)).getBoolean("verified"))
        visit(ids.first())
        reject("stale") { call("apply", selection(ids, UUID.randomUUID().toString())) }
        val inverse = selection(ids, batch)
        assertEquals(520, call("preview", inverse).getJSONArray("changes").length())
        assertTrue(call("apply", inverse).getBoolean("verified"))
        assertEquals(261, count("places WHERE archived=0 AND updated_at=1"))
        assertEquals(261, count("place_geofence_configs WHERE enabled=1"))
        assertEquals(261, count("place_links"))
        assertEquals(1, count("place_events WHERE event_uuid='later'"))
        assertEquals(0, count("hub_preferences WHERE namespace LIKE 'places.collection.v1:%'"))
    }

    @Test fun laterIntentBlocksTheWholeInverseAndOptOutBlocksImport() = runBlocking {
        val ids = seed(2)
        val payload = selection(ids)
        db.execSQL("UPDATE place_geofence_configs SET enabled=0 WHERE place_uuid=?", arrayOf(ids.last()))
        reject("stale") { call("preview", payload) }
        db.execSQL("UPDATE place_geofence_configs SET enabled=1 WHERE place_uuid=?", arrayOf(ids.last()))
        assertTrue(call("apply", payload).getBoolean("verified"))
        val inverse = selection(ids, payload.getString("id"))
        db.execSQL("UPDATE hub_preferences SET json=? WHERE namespace=?",
            arrayOf(JSONObject().put("state", "HISTORICAL").toString(), "places.collection.v1:" + ids.first()))
        reject("stale") { call("apply", inverse) }
        assertEquals(2, count("places WHERE archived=1"))
    }

    @Test fun staleOrUntrustedBatchStopsBeforeAnyChange() = runBlocking {
        val ids = seed(3)
        val payload = selection(ids)
        reject("write_denied") { call("preview", payload, false) }
        reject("duplicate_target") { call("apply", selection(listOf(ids.first(), ids.first()))) }
        reject("invalid_request") {
            val mixed = selection(ids)
            mixed.getJSONArray("changes").put(JSONObject().put("action", "places.merge"))
            call("apply", mixed)
        }
        reject("wrong_profile") {
            val wrong = selection(ids)
            wrong.getJSONArray("changes").getJSONObject(0).put("profile", "other")
            call("apply", wrong)
        }
        db.execSQL("UPDATE places SET nickname='Edited' WHERE uuid=?", arrayOf(ids.first()))
        reject("stale") { call("apply", payload) }
        val refreshed = selection(ids)
        visit(ids.last())
        reject("stale") { call("apply", refreshed) }
        assertEquals(0, count("places WHERE archived=1"))
        assertEquals(0, count("hub_preferences WHERE namespace LIKE 'places.collection.v1:%'"))
    }
}
