package com.gernalix.personalhub.bridge

import android.content.Context
import android.util.AtomicFile
import android.os.SystemClock
import com.gernalix.personalhub.core.database.DatabaseProfiles
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.interfaces.ECPublicKey

internal data class BridgeGrant(val profile: String, val key: ECPublicKey, val write: Boolean)

internal object BridgeAuthorization {
    private val lock = Mutex()
    private data class StagedKey(val profile: String, val encoded: String, val deadline: Long)
    @Volatile private var staged: StagedKey? = null

    fun stage(context: Context, encoded: String): String {
        bridgeRequire(current(context) == null, "already_paired")
        val key = BridgeProtocol.publicKey(encoded)
        staged = StagedKey(DatabaseProfiles.activeProfileId(context), encoded, SystemClock.elapsedRealtime() + 15 * 60_000)
        return BridgeProtocol.head(key.encoded)
    }

    fun stagedFor(profile: String): String? =
        staged?.takeIf { it.profile == profile && it.deadline >= SystemClock.elapsedRealtime() }?.encoded

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "data-bridge.json"))

    fun current(context: Context): BridgeGrant? {
        val settings = try {
            JSONObject(file(context).readFully().toString(Charsets.UTF_8))
        } catch (_: java.io.FileNotFoundException) {
            return null
        }
        return BridgeGrant(
            profile = settings.getString("profile"),
            key = BridgeProtocol.publicKey(settings.getString("publicKey")),
            write = settings.getBoolean("write"),
        )
    }

    suspend fun authorize(context: Context, encoded: String, write: Boolean): BridgeGrant = lock.withLock {
        val grant = BridgeGrant(DatabaseProfiles.activeProfileId(context), BridgeProtocol.publicKey(encoded), write)
        bridgeRequire(current(context) == null, "already_paired")
        persist(context, JSONObject().put("profile", grant.profile).put("publicKey", encoded).put("write", write))
        staged = null
        grant
    }

    suspend fun changeWrite(context: Context, write: Boolean): BridgeGrant = lock.withLock {
        val grant = current(context)?.takeIf { it.profile == DatabaseProfiles.activeProfileId(context) }
            ?: throw BridgeFailure("wrong_profile")
        val encoded = java.util.Base64.getEncoder().encodeToString(grant.key.encoded)
        persist(context, JSONObject().put("profile", grant.profile).put("publicKey", encoded).put("write", write))
        grant.copy(write = write)
    }

    suspend fun revoke(context: Context) = lock.withLock {
        staged = null
        val storage = file(context)
        storage.delete()
        check(current(context) == null)
    }

    suspend fun <T> withGrant(context: Context, block: suspend (BridgeGrant) -> T): T = lock.withLock {
        val grant = current(context) ?: throw BridgeFailure("disabled")
        bridgeRequire(grant.profile == DatabaseProfiles.activeProfileId(context), "wrong_profile")
        block(grant)
    }

    private fun persist(context: Context, settings: JSONObject) {
        val storage = file(context)
        val output = storage.startWrite()
        try {
            val data = settings.toString().toByteArray()
            output.write(data)
            storage.finishWrite(output)
            check(storage.readFully().contentEquals(data))
        } catch (failure: Exception) {
            storage.failWrite(output)
            throw failure
        }
    }
}
