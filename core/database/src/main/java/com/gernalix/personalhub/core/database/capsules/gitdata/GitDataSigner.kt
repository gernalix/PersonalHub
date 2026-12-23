package com.gernalix.personalhub.core.database.capsules.gitdata

import android.util.Base64
import org.json.JSONObject
import java.security.Signature
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec

/** Verification of preserved signed history batches. No private key or signing consumer remains.
 * Embedded public keys prove payload integrity, not independent device-origin authentication.
 */
internal object GitDataSigner {
    fun verify(bytes: ByteArray, signatureDocument: ByteArray): Boolean = runCatching {
        val document = JSONObject(String(signatureDocument, Charsets.UTF_8))
        require(document.getInt("format_version") == 1)
        require(document.getString("algorithm") == "SHA256withECDSA")
        require(document.getString("payload_sha256") == GitDataFormat.sha256(bytes))
        val publicBytes = Base64.decode(
            document.getString("public_key_spki_base64"),
            Base64.DEFAULT,
        )
        val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicBytes))
        val signature = Base64.decode(document.getString("signature_base64"), Base64.DEFAULT)
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(bytes)
            verify(signature)
        }
    }.getOrDefault(false)

}
