package com.gernalix.personalhub.bridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GeofenceHistoryBridgeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair().public as ECPublicKey

    @After fun cleanup() { PersonalHubDatabase.resetForTests() }

    private suspend fun call(profile: String, request: String): JSONObject {
        val bytes = request.toByteArray()
        return BridgeOperations.execute(context, BridgeGrant(profile, key, false), BridgeProtocol.parse(bytes), bytes) as JSONObject
    }

    @Test fun geofenceHistoryAcceptsReadOnlyGrantAndRejectsCrossProfileOrInvalidParameters() = runBlocking {
        val profile = DatabaseProfiles.activeProfileId(context)
        PersonalHubDatabase.get(context).openHelper.writableDatabase
        val request = """{"cmd":"geofence_history","kind":"coverage","limit":1}"""
        val result = call(profile, request)
        assertTrue(result.getJSONArray("rows").length() == 0)
        assertEquals(30, result.getInt("retention_days"))
        val schema = call(profile, """{"cmd":"schema"}""")
        assertTrue(schema.getJSONObject("read_commands").getJSONObject("geofence_history")
            .getJSONArray("kinds").toString().contains("\"visit\""))
        val visits = """{"cmd":"geofence_history","kind":"visit","limit":1}"""
        assertEquals(0, call(profile, visits).getInt("missed_check_ins"))
        for ((target, input, code) in listOf(
            Triple("wrong-profile", request, "wrong_profile"),
            Triple("wrong-profile", visits, "wrong_profile"),
            Triple(profile, """{"cmd":"geofence_history","kind":"visit","before":"1"}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"visit","before":"1:00"}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"visit","before":"1:-1"}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"transition","before":"1:2"}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"invalid"}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"coverage","limit":51}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"coverage","from_ms":100,"to_ms":50}""", "invalid_request"),
            Triple(profile, """{"cmd":"geofence_history","kind":"coverage","profile":"other"}""", "invalid_request"),
        )) {
            val error = runCatching { call(target, input) }.exceptionOrNull()
            assertTrue(error is BridgeFailure)
            assertEquals(code, (error as BridgeFailure).code)
        }
    }
}
