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
class PlacesImportRetirementTest {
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

    private fun visit(id: String, source: String = "Luoghi", type: String = "CHECK_IN") {
        val event = UUID.randomUUID().toString()
        db.execSQL("""INSERT INTO place_events(event_uuid,session_uuid,place_id,event_type,timestamp,source)
            VALUES(?,?,?,?,2,?)""", arrayOf(event, event, id, type, source))
    }

    private suspend fun review() = call("places_review", JSONObject(), false)

    private suspend fun selection(archive: List<String>): JSONObject {
        val change = JSONObject().put("action", "places.retire_imports").put("profile", profile)
            .put("archive", JSONArray(archive)).put("revision", review().getString("revision"))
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

    @Test fun retirementKeepsEveryPlaceAndVisitIncludingMatchedPersonalAndAlreadyArchivedPlaces() = runBlocking {
        val ids = seed(266)
        db.beginTransaction()
        try {
            for ((i, id) in ids.withIndex()) {
                if (i != 265) visit(id, "Google Timeline")
                if (i < 261) {
                    db.execSQL("UPDATE places SET archived=1 WHERE uuid=?", arrayOf(id))
                    db.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)",
                        arrayOf("places.collection.v1:$id", JSONObject().put("state", "HISTORICAL").toString()))
                }
            }
            // Two personal records also carry old Google links. One has no visits.
            for (id in ids.takeLast(2)) db.execSQL("UPDATE places SET source_app='Luoghi' WHERE uuid=?", arrayOf(id))
            db.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)",
                arrayOf("places.collection.v1:" + ids[263], JSONObject().put("state", "SAVED").toString()))
            db.execSQL("UPDATE place_geofence_configs SET enabled=0 WHERE place_uuid=?", arrayOf(ids[263]))
            db.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('places.automatic-radius.v1','{}')")
            db.execSQL("""INSERT INTO place_links(place_uuid,owner_app,owner_type,owner_id,created_at,updated_at)
                VALUES(?,'Luoghi','visit_geofence_candidate','fixture',1,1)""", arrayOf(ids.first()))
            for (id in listOf(ids.first(), "osm:node:fixture")) {
                db.execSQL("""INSERT INTO place_geofence_transition_log(place_uuid,transition,bucket,created_at)
                    VALUES(?,'ENTER',1,1)""", arrayOf(id))
            }
            for ((i, source) in listOf("OpenStreetMap / Fødevarestyrelsen", "OpenStreetMap/Nominatim").withIndex()) {
                db.execSQL("""INSERT INTO place_geo_metadata(place_uuid,latitude_snapshot,longitude_snapshot,
                    source,status,raw_json,search_text,fetched_at) VALUES(?,56,12,?,'FOUND','{}','',1)""",
                    arrayOf(ids[i], source))
            }
            visit(ids[261], "Luoghi geofence automatic", "CHECK_OUT")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val before = review()
        assertEquals(2, before.getInt("archive_candidates"))
        assertEquals(0, before.getInt("unvisited_imports"))
        assertEquals(266, before.getInt("events"))
        assertEquals(265, before.getInt("check_ins"))
        val payload = selection(ids.slice(261..262))
        val operation = JSONObject().put("id", payload.getString("id"))
        val preview = call("preview", payload)
        assertTrue(preview.getJSONArray("changes").length() > 512)
        assertEquals(before.getString("revision"), review().getString("revision"))
        val applied = call("apply", payload)
        assertTrue(applied.getBoolean("verified"))
        assertFalse(applied.getBoolean("undo_supported"))
        assertEquals(preview.getJSONArray("changes").toString(), applied.getJSONArray("changes").toString())
        DatabaseVault.validate(context, context.noBackupFilesDir.resolve(applied.getString("pre_retirement_backup")))
        val after = review()
        for (field in listOf("events_revision", "places_revision")) assertEquals(before.getString(field), after.getString(field))
        assertEquals(0, after.getJSONObject("remove").length())
        assertEquals(0, after.getInt("archive_candidates"))
        assertEquals(263, count("places WHERE archived=1 AND updated_at=1"))
        assertEquals(2, count("places WHERE source_app='Luoghi' AND archived=0"))
        assertEquals(1, count("places WHERE source_app='Google Timeline' AND archived=0"))
        assertEquals(1, count("place_links WHERE owner_app='Luoghi'"))
        assertEquals(1, count("place_geo_metadata WHERE source='OpenStreetMap/Nominatim'"))
        assertEquals(1, count("place_geofence_transition_log WHERE transition='USER_OPT_OUT'"))
        assertEquals(1, count("place_geofence_transition_log WHERE transition='ENTER'"))
        assertEquals(1, count("hub_preferences WHERE namespace='places.automatic-radius.v1'"))
        assertTrue(call("apply", payload).getBoolean("duplicate"))
        assertTrue(call("verify", operation).getBoolean("verified"))
        assertEquals(applied.getJSONArray("changes").length(), call("receipt", operation).getJSONArray("changes").length())
        reject("id_conflict") { call("apply", selection(emptyList()).put("id", payload.getString("id"))) }
        reject("no_change") { call("preview", selection(emptyList())) }
    }

    @Test fun firstVisitBetweenReviewAndWriteInvalidatesTheEntireRequest() = runBlocking {
        val ids = seed(2)
        visit(ids.first(), "Google Timeline")
        assertEquals(1, review().getInt("unvisited_imports"))
        val payload = selection(listOf(ids.first()))
        reject("stale") { call("preview", payload) }
        visit(ids.last(), "Google Timeline", "CHECK_OUT")
        reject("stale") { call("apply", payload) }
        val refreshed = selection(ids)
        call("preview", refreshed)
        visit(ids.first())
        reject("stale") { call("apply", refreshed) }
        assertEquals(2, count("places WHERE archived=0"))
        assertEquals(2, count("place_links"))
        assertEquals(3, count("place_events"))
    }

    @Test fun noArchiveByLinkAloneOrAfterUserEditAndNoMixedOrUntrustedCommand() = runBlocking {
        val ids = seed(3)
        ids.forEach { visit(it) }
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
        db.execSQL("UPDATE places SET source_app='Luoghi' WHERE uuid=?", arrayOf(ids.first()))
        reject("stale") { call("apply", selection(ids)) }
        assertEquals(3, count("place_links"))
        assertEquals(3, count("places WHERE archived=0"))
    }
}
