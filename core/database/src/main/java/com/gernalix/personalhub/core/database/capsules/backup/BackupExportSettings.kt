package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context

data class BackupExportChoice(val mode: BackupProtectionMode, val recipient: String?, val revision: Long)

/** Device-local export policy. No private recovery identity is stored here. */
object BackupExportSettings {
    private val lock = Any()
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("personalhub_transfer", 0)

    fun capture(context: Context): BackupExportChoice = synchronized(lock) {
        val prefs = preferences(context)
        BackupExportChoice(if (prefs.getBoolean("bundle_encryption_enabled", true)) BackupProtectionMode.ENCRYPTED
            else BackupProtectionMode.PLAINTEXT, prefs.getString("bundle_recipient", null),
            prefs.getLong("bundle_settings_revision", 0))
    }

    fun setEncryptionEnabled(context: Context, enabled: Boolean) = synchronized(lock) {
        val prefs = preferences(context)
        if (prefs.getBoolean("bundle_encryption_enabled", true) != enabled) {
            check(prefs.edit().putBoolean("bundle_encryption_enabled", enabled)
                .putLong("bundle_settings_revision", Math.addExact(prefs.getLong("bundle_settings_revision", 0), 1)).commit())
        }
    }

    fun setRecipient(context: Context, value: String) {
        val normalized = value.trim()
        require(BackupFileProtection.validateRecipient(normalized)) { "Invalid backup recipient" }
        synchronized(lock) {
            val prefs = preferences(context)
            if (prefs.getString("bundle_recipient", null) != normalized) {
                check(prefs.edit().putString("bundle_recipient", normalized)
                    .putLong("bundle_settings_revision", Math.addExact(prefs.getLong("bundle_settings_revision", 0), 1)).commit())
            }
        }
    }
}
