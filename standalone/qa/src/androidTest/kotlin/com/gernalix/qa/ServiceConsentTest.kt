package com.gernalix.qa

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.common.backup.BackupEngine
import com.gernalix.common.backup.BackupOwner
import com.gernalix.common.settings.LocalIntegration
import com.gernalix.common.settings.ServiceOption
import com.gernalix.common.storage.ProductSchema
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServiceConsentTest {
    private val base: Context = ApplicationProvider.getApplicationContext()
    private val app = object : ContextWrapper(base), BackupOwner {
        val root = File(base.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = root
        override val backups by lazy { BackupEngine(this, ProductSchema.SettingsOnly) }
    }
    private var fail = false
    private val service = ServiceOption(UUID.randomUUID().toString(), "Synthetic", object : LocalIntegration {
        override val description = "Synthetic service"
        override fun onConsentChanged(enabled: Boolean) { check(!fail) }
        override fun configure(activity: Activity) = Unit
    })

    @Test fun noConsentOnCreationCopyOrRestoreAndNoGrantOnFailure() {
        val store = app.backups.profiles
        val id = store.profiles().active.id
        val scope = store.serviceScope()
        assertFalse(service.enabled(app))
        fail = true
        assertThrows(IllegalStateException::class.java) { service.setEnabled(app, true, scope) }
        assertFalse(service.enabled(app))
        fail = false
        service.setEnabled(app, true, scope)
        assertTrue(service.enabled(app))
        store.rename(id, "Updated")
        assertTrue(service.enabled(app))
        val snapshot = store.capture(app.root)
        store.switchTo(store.create("New", cloneActive = true).id)
        assertFalse(service.enabled(app))
        assertThrows(IllegalArgumentException::class.java) { service.setEnabled(app, true, scope) }
        store.switchTo(id)
        assertTrue(service.enabled(app))
        val oldRevision = store.revision()
        store.replaceAll(id, snapshot.files, id)
        assertFalse(service.enabled(app))
        assertThrows(IllegalArgumentException::class.java) { store.change(id, "Stale", oldRevision) {} }
        val fresh = store.serviceScope()
        service.setEnabled(app, true, fresh)
        service.setEnabled(app, false, fresh)
        assertFalse(service.enabled(app))
    }
}
