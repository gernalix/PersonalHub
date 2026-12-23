package com.gernalix.personalhub.bridge

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal class BridgeFailure(val code: String) : RuntimeException(code)

internal fun bridgeRequire(condition: Boolean, code: String = "invalid_request") {
    if (!condition) throw BridgeFailure(code)
}

internal object BridgeProtocol {
    const val VERSION = 1
    const val MAX_REQUEST = 32 * 1024
    const val MAX_RESPONSE = 512 * 1024
    const val CHALLENGE_BYTES = 32
    private val domain = "PersonalHub Data Bridge v1\u0000".toByteArray()
    private val ecParameters by lazy {
        java.security.AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun publicKey(encoded: String): ECPublicKey {
        bridgeRequire(encoded.length in 100..140, "invalid_key")
        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded)))
        } catch (_: Exception) {
            throw BridgeFailure("invalid_key")
        }
        bridgeRequire(key is ECPublicKey, "invalid_key")
        key as ECPublicKey
        val params = key.params
        bridgeRequire(
            params.curve == ecParameters.curve && params.generator == ecParameters.generator &&
                params.order == ecParameters.order && params.cofactor == ecParameters.cofactor &&
                Base64.getEncoder().encodeToString(key.encoded) == encoded,
            "invalid_key",
        )
        return key
    }

    fun head(bytes: ByteArray): String = sha256(bytes).take(16).chunked(4).joinToString(" ")

    fun verifies(key: ECPublicKey, challenge: ByteArray, body: ByteArray, proof: ByteArray): Boolean = try {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(domain)
            update(challenge)
            update(body)
            verify(proof)
        }
    } catch (_: java.security.SignatureException) {
        false
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    fun readFrame(stream: DataInputStream, max: Int): ByteArray {
        val size = stream.readInt()
        bridgeRequire(size in 1..max)
        return ByteArray(size).also(stream::readFully)
    }

    fun writeResponse(stream: DataOutputStream, response: JSONObject) {
        val json = response.toString().toByteArray()
        val bytes = if (json.size <= MAX_RESPONSE) json else error("response_too_large").toString().toByteArray()
        stream.writeInt(bytes.size)
        stream.write(bytes)
        stream.flush()
    }

    fun success(data: Any) = JSONObject().put("ok", true).put("data", data)
    fun error(code: String) = JSONObject().put("ok", false).put("error", code)

    fun parse(body: ByteArray): JSONObject {
        try {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString()
            return JsonReader(StringReader(text)).use { reader ->
                val result = StrictJson(reader).read(0)
                bridgeRequire(result is JSONObject && reader.peek() == JsonToken.END_DOCUMENT)
                result as JSONObject
            }
        } catch (_: Exception) {
            throw BridgeFailure("invalid_request")
        }
    }

    private class StrictJson(private val reader: JsonReader) {
        private var items = 0

        fun read(depth: Int): Any {
            bridgeRequire(depth <= 8 && ++items <= 1200)
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        bridgeRequire(key.length in 1..60 && !has(key))
                        put(key, read(depth + 1))
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                    reader.beginArray()
                    while (reader.hasNext()) put(read(depth + 1))
                    reader.endArray()
                }
                JsonToken.STRING -> reader.nextString().also { value ->
                    bridgeRequire(value.length <= 8_192 &&
                        value.codePoints().noneMatch { it == 0 || it in 0xD800..0xDFFF })
                }
                JsonToken.NUMBER -> reader.nextString().toLongOrNull() ?: throw BridgeFailure("invalid_request")
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
                else -> throw BridgeFailure("invalid_request")
            }
        }
    }
}

internal fun JSONObject.fields(vararg names: String) {
    val allowed = names.toSet()
    bridgeRequire(keys().asSequence().all { it in allowed })
}

internal fun JSONObject.string(name: String, max: Int = 200): String =
    (opt(name) as? String)?.takeIf { it.isNotBlank() && it.length <= max && '\u0000' !in it }
        ?: throw BridgeFailure("invalid_request")

internal fun JSONObject.optionalString(name: String, max: Int = 200): String? =
    if (!has(name)) null else string(name, max)

internal fun JSONObject.integer(name: String): Long =
    (opt(name) as? Long) ?: throw BridgeFailure("invalid_request")
