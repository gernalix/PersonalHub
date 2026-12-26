package com.gernalix.common.settings

import android.app.Activity
import android.app.Application
import android.content.Context
import com.gernalix.common.backup.BackupEngine
import com.gernalix.common.backup.BackupOwner
import com.gernalix.common.storage.ProductSchema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Implement only when this app can configure and use the service on its own.
 * Consent changes run on an I/O thread. configure runs on the main thread. All work must check consent.
 */
interface LocalIntegration {
    val description: String
    fun onConsentChanged(enabled: Boolean)
    fun configure(activity: Activity)
}

class ServiceOption(val key: String, val title: String, val integration: LocalIntegration) {
    private fun preferences(context: Context) = context.getSharedPreferences("optional_services", Context.MODE_PRIVATE)

    fun enabled(context: Context) = preferences(context).getBoolean(key, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = preferences(context)
        if (enabled == this.enabled(context)) return
        check(prefs.edit().putBoolean(key, enabled).commit())
        try {
            integration.onConsentChanged(enabled)
        } catch (error: Exception) {
            if (enabled) prefs.edit().remove(key).commit()
            throw error
        }
    }
}

/** Products can supply a domain schema and self-contained adapters. There is no app registry. */
open class SettingsApplication : Application(), BackupOwner {
    protected open val schema: ProductSchema = ProductSchema.SettingsOnly
    internal val databaseVersion: Int get() = schema.version
    open val distribution: String get() = getString(R.string.play_build)
    protected open val workflowy: LocalIntegration? = null
    protected open fun services(): List<ServiceOption> = listOfNotNull(
        workflowy?.let { ServiceOption("workflowy", getString(R.string.workflowy_title), it) }
    )
    val options by lazy { services().also { check(it.distinctBy { option -> option.key }.size == it.size) } }
    final override val backups by lazy { BackupEngine(this, schema).also { it.start() } }

    override fun onCreate() {
        super.onCreate()
        // Reconcile persisted work even when the first screen is a product feature.
        CoroutineScope(Dispatchers.IO).launch { try { backups } catch (_: Exception) { /* Retried on access. */ } }
    }
}
