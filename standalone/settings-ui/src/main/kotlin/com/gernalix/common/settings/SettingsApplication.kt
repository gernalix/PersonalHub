package com.gernalix.common.settings

import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import com.gernalix.common.storage.ProfileStore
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

    private fun scope(context: Context) = (context.applicationContext as BackupOwner).backups.profiles.serviceScope()

    /** Called at every entry point, including scheduled or resumed service work. Never exported. */
    fun enabled(context: Context): Boolean {
        val granted = preferences(context).getString(key, null) ?: return false
        return granted == scope(context)
    }

    @Synchronized fun setEnabled(context: Context, enabled: Boolean, expectedScope: String) {
        require(scope(context) == expectedScope)
        val prefs = preferences(context)
        if (enabled == this.enabled(context)) return
        check(prefs.edit().putString(key, if (enabled) expectedScope else null).commit())
        try {
            integration.onConsentChanged(enabled)
            if (enabled) check(scope(context) == expectedScope)
        } catch (error: Exception) {
            if (enabled) prefs.edit().remove(key).commit()
            throw error
        }
    }
}

/** A product owns its optional screen and uses its own active profile. */
interface ProductSettings {
    val title: Int
    val summary: Int
    val schema: ProductSchema
    @Composable fun Content(profiles: ProfileStore, profileId: String, scope: String)
    fun onStart(host: SettingsApplication) = Unit
}

/** Products can supply a domain schema and self-contained adapters. There is no app registry. */
open class SettingsApplication : Application(), BackupOwner {
    open val productSettings: ProductSettings? = null
    protected open val schema: ProductSchema get() = productSettings?.schema ?: ProductSchema.SettingsOnly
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
        CoroutineScope(Dispatchers.IO).launch { try { backups; productSettings?.onStart(this@SettingsApplication) } catch (_: Exception) { /* Retried on access. */ } }
    }
}
