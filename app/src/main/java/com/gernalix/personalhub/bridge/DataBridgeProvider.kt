package com.gernalix.personalhub.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import androidx.core.os.bundleOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** ADB starts one short-lived local connection. The provider has no data methods. */
class DataBridgeProvider : ContentProvider() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val occupied = AtomicBoolean()
    private val random by lazy { SecureRandom() }

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != SHELL_UID) throw SecurityException("ADB shell required")
        val app = requireNotNull(context).applicationContext
        if (method == "stage_key_v1" && extras?.isEmpty != false && arg != null) {
            return try {
                bundleOf("fingerprint" to BridgeAuthorization.stage(app, arg))
            } catch (failure: BridgeFailure) {
                bundleOf("code" to failure.code)
            } catch (_: Exception) {
                bundleOf("code" to "unavailable")
            }
        }
        if (method != "connect_v1" || arg != null || extras?.isEmpty == false) {
            return bundleOf("code" to "invalid_request")
        }
        val paired = runCatching { BridgeAuthorization.current(app) != null }.getOrDefault(false)
        if (!paired) return bundleOf("code" to "disabled")
        if (!occupied.compareAndSet(false, true)) return bundleOf("code" to "busy")

        val name = "ph.bridge." + UUID.randomUUID().toString().replace("-", "")
        val listener = try {
            LocalServerSocket(name)
        } catch (_: java.io.IOException) {
            occupied.set(false)
            return bundleOf("code" to "unavailable")
        }
        val expiry = scope.launch {
            delay(10_000)
            runCatching(listener::close)
        }
        scope.launch {
            try {
                listener.accept().use { peer ->
                    expiry.cancel()
                    listener.close()
                    if (peer.peerCredentials.uid != SHELL_UID) return@use
                    val rehearsing = AtomicBoolean()
                    val deadline = scope.launch {
                        delay(24_000)
                        if (rehearsing.get()) delay(120_000)
                        runCatching(peer::shutdownInput)
                        runCatching(peer::shutdownOutput)
                        runCatching(peer::close)
                    }
                    try {
                        exchange(peer, rehearsing)
                    } finally {
                        deadline.cancel()
                    }
                }
            } catch (_: java.io.IOException) {
                // Transport loss. There is no data in system logs.
            } finally {
                expiry.cancel()
                runCatching(listener::close)
                occupied.set(false)
            }
        }
        return bundleOf("socket" to name)
    }

    private suspend fun exchange(peer: LocalSocket, rehearsing: AtomicBoolean) {
        peer.soTimeout = 8_000
        val output = DataOutputStream(peer.outputStream)
        val input = DataInputStream(peer.inputStream)
        val challenge = ByteArray(BridgeProtocol.CHALLENGE_BYTES).also(random::nextBytes)
        output.write(challenge)
        output.flush()
        // Provisioning changes and operations use the same lock only after the
        // client has finished sending the complete bounded request.
        val response = try {
            val proof = BridgeProtocol.readFrame(input, 80)
            val body = BridgeProtocol.readFrame(input, BridgeProtocol.MAX_REQUEST)
            val app = requireNotNull(context).applicationContext
            BridgeAuthorization.withGrant(app) { grant ->
                bridgeRequire(BridgeProtocol.verifies(grant.key, challenge, body, proof), "authentication")
                val request = BridgeProtocol.parse(body)
                // Only a signed Places retirement needs time for a complete database rehearsal.
                val retirement = grant.write && request.optString("cmd") in setOf("preview", "apply") &&
                    BridgeOperations.hasRetirement(request)
                rehearsing.set(retirement)
                withTimeout(if (retirement) 120_000L else 12_000L) {
                    BridgeProtocol.success(BridgeOperations.execute(app, grant, request, body))
                }
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            BridgeProtocol.error("timeout")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: BridgeFailure) {
            BridgeProtocol.error(failure.code)
        } catch (_: android.database.sqlite.SQLiteConstraintException) {
            BridgeProtocol.error("constraint")
        } catch (_: IllegalArgumentException) {
            BridgeProtocol.error("invalid_request")
        } catch (_: Exception) {
            BridgeProtocol.error("unavailable")
        }
        BridgeProtocol.writeResponse(output, response)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? =
        throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int =
        throw UnsupportedOperationException()

    private companion object {
        const val SHELL_UID = 2000
    }
}
