package com.gernalix.personalhub

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import com.gernalix.personalhub.capsules.settings.BackupProtectionPanel
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.capsules.backup.BackupExportSettings
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import com.gernalix.personalhub.core.database.capsules.backup.CompleteBackupExport
import com.gernalix.personalhub.core.ui.HubTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BackupProtectionPanelDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun realSwitchRemainsUsableWhileACompleteExportHoldsTheVault() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa14")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outcome = AtomicReference<Boolean>()
        val failure = AtomicReference<Throwable>()
        val publisher = HeldPublisher(entered, release)
        val files = publisher.files
        HubAutoExport.setSchedulerForTests(object : HubAutoExport.Scheduler {
            override fun cancelLegacyWork(context: Context) = Unit
            override fun enqueuePeriodicRecovery(context: Context) = Unit
            override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) = Unit
        })
        context.getSharedPreferences("personalhub_transfer", 0).edit().clear()
            .putString("tree_uri", "content://fixture/tree/root").commit()
        BackupExportSettings.setEncryptionEnabled(context, false)
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val job = Thread {
            try { outcome.set(CompleteBackupExport.export(context)) }
            catch (error: Throwable) { failure.set(error) }
        }
        try {
            compose.setContent { HubTheme {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState())) {
                    BackupProtectionPanel()
                }
            } }
            job.start()
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            compose.onNode(isToggleable()).assertIsOff().performClick().assertIsOn()
            assertEquals(BackupProtectionMode.ENCRYPTED, BackupExportSettings.capture(context).mode)
            assertEquals(1L, release.count) // The UI toggle finished before the held export was released.
            release.countDown(); job.join(30_000)
            assertFalse(job.isAlive)
            failure.get()?.let { throw AssertionError("Export fixture failed", it) }
            assertEquals(true, outcome.get())
            assertTrue(files.keys.single().endsWith(".phbackup.zip"))
            assertTrue(CompleteBackupExport.dirty(context))
            assertFalse(CompleteBackupExport.export(context)) // Missing key must not produce plaintext.
            assertEquals(1, files.size)
            compose.onNode(isToggleable()).performClick().assertIsOff()
            assertEquals(BackupProtectionMode.PLAINTEXT, BackupExportSettings.capture(context).mode)
        } finally {
            release.countDown(); if (job.isAlive) job.join(30_000)
            check(!job.isAlive) { "Export fixture still owns the vault" }
            DatabaseVault.setExportPublisherFactoryForTests(null)
            HubAutoExport.resetSchedulerForTests()
        }
    }

    private class HeldPublisher(private val entered: CountDownLatch, private val release: CountDownLatch) : DatabaseVault.ExportPublisher {
        val files = linkedMapOf<String, ByteArray>()
        private inner class Document(override val name: String) : DatabaseVault.ExportFile {
            override val identity get() = name
            override fun delete() = files.remove(name) != null
        }
        override fun create(name: String): DatabaseVault.ExportFile = Document(name).also { files[name] = byteArrayOf() }
        override fun open(identity: String): DatabaseVault.ExportFile? = if (identity in files) Document(identity) else null
        override fun find(name: String) = open(name)
        override fun list() = files.keys.map { Document(it) }
        override fun rename(source: DatabaseVault.ExportFile, newName: String): DatabaseVault.ExportFile {
            files[newName] = files.remove(source.identity)!!; return Document(newName)
        }
        override fun writeFrom(source: File, target: DatabaseVault.ExportFile) {
            entered.countDown()
            check(release.await(30, TimeUnit.SECONDS)) { "UI did not release the export fixture" }
            files[target.identity] = source.readBytes()
        }
        override fun openRead(source: DatabaseVault.ExportFile) = files.getValue(source.identity).inputStream()
    }
}
