package com.gernalix.soldi

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The non-exportable key belongs to this installation. The app excludes all preferences from backup. */
internal class BankAccess(context: Context, private val base: String, storage: String = "read_only_banks") {
    private val prefs = context.getSharedPreferences(storage, Context.MODE_PRIVATE)
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    val serviceHost: String? = base.takeIf(String::isNotEmpty)?.let { java.net.URI(it).host }
    val session get() = prefs.getString("session", null)
    val scope get() = prefs.getString("scope", null)
    val enabled get() = prefs.getBoolean("automatic", false) && session != null && scope != null
    val result get() = BankResult.valueOf(prefs.getString("result", null) ?: BankResult.NEVER.name)
    val lastSuccessMs get() = prefs.getLong("last_success_ms", 0).takeIf { it > 0 }

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        check(prefs.edit().apply(block).commit())
    }

    /** Budget is device-wide. Changing a token or restoring a database never buys another attempt. */
    fun quota(): BankQuota {
        val n = prefs.getInt("attempts", 0)
        check(n in 0..MAX_ATTEMPTS)
        return BankQuota(List(n) { prefs.getLong("attempt_" + it + "_ms", -1L) },
            prefs.getLong("hold_until_ms", 0))
    }

    fun save(quota: BankQuota) = edit {
        putLong("hold_until_ms", quota.notBeforeMs)
        putInt("attempts", quota.attemptsMs.size)
        repeat(MAX_ATTEMPTS) {
            val name = "attempt_" + it + "_ms"
            if (it < quota.attemptsMs.size) putLong(name, quota.attemptsMs[it]) else remove(name)
        }
    }

    private fun alias(session: String) = "bank-service-" + session
    private fun aad(scope: String) = (base + "|" + scope).encodeToByteArray()

    fun connect(activeScope: String, credential: String) {
        require(base.isNotEmpty() && validBearer(credential))
        val old = session
        val id = UUID.randomUUID().toString()
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias(id), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setKeySize(256)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad(activeScope))
            val bytes = credential.encodeToByteArray()
            val sealed = try { cipher.doFinal(bytes) } finally { bytes.fill(0) }
            val blob = Base64.encodeToString(cipher.iv + sealed, Base64.NO_WRAP)
            check(open(id, activeScope, blob) == credential)
            edit {
                putString("session", id)
                putString("scope", activeScope)
                putString("credential", blob)
                putString("result", BankResult.NEVER.name)
                remove("last_success_ms")
                remove("automatic")
            }
        } catch (failure: Exception) {
            store.deleteEntry(alias(id))
            throw failure
        }
        if (old != null) store.deleteEntry(alias(old))
    }

    private fun open(id: String, owner: String, blob: String): String {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store.getKey(alias(id), null) as SecretKey,
            GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(aad(owner))
        val bytes = cipher.doFinal(raw, 12, raw.size - 12)
        return try { bytes.decodeToString().also { check(validBearer(it)) } } finally { bytes.fill(0) }
    }

    fun token() = open(checkNotNull(session), checkNotNull(scope), checkNotNull(prefs.getString("credential", null)))

    fun automatically(value: Boolean) = edit { putBoolean("automatic", value) }

    fun record(outcome: BankResult, successMs: Long? = null) = edit {
        putString("result", outcome.name)
        if (successMs != null) putLong("last_success_ms", successMs)
    }

    fun disconnect(revoked: Boolean) {
        val old = session
        edit {
            remove("session")
            remove("credential")
            remove("automatic")
            if (!revoked) {
                remove("scope")
                remove("last_success_ms")
            }
            putString("result", if (revoked) BankResult.RECONNECT.name else BankResult.NEVER.name)
        }
        if (old != null) store.deleteEntry(alias(old))
    }
}
