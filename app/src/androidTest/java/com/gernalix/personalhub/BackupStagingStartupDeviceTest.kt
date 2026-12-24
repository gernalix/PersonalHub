package com.gernalix.personalhub

import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Run seed, finish instrumentation, then readback in a fresh actual Application process. */
class BackupStagingStartupDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val id = "6c92c59d-3fba-486b-b681-44430cbbcb48"
    private val names get() = listOf("personalhub-bundle-123.zip", "complete-backup-import-456.tmp",
        "backup-readback-789.tmp", "retention-probe-42.tmp", "committed-archive-$id.sqlite",
        "backup-protection/transfer-456.restored", "bundle-$id/profiles/personal.db",
        "database-bundle-$id/profile-0.db", "restore-profiles-$id/profile-0.db")
    private fun guard() {
        check(context.packageName == "com.gernalix.personalhub.qa17")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertTrue(context.applicationContext is PersonalHubApplication)
        assertTrue(DatabaseStartupGate.status(context).ready)
    }
    private fun durable() = File(context.noBackupFilesDir, "qa-staging-startup/recovery-copy.db")
    private fun acquired() = File(context.filesDir, "qa-staging-startup/acquired-document.bin")
    private fun unrelated() = File(context.cacheDir, "qa-staging-startup-user-note")
    private fun write(file: File) { file.parentFile!!.mkdirs(); file.writeText("synthetic startup fixture") }

    @Test fun seedAbandonedStagingForTheNextMainProcess() {
        guard()
        names.forEach { name -> write(File(context.cacheDir, name)) }
        listOf(durable(), acquired(), unrelated()).forEach(::write)
        check(context.getSharedPreferences("qa_staging_startup", 0).edit().putInt("old_pid", Process.myPid()).commit())
        // Nothing sweeps live staging in this process, even after creating the new files.
        names.forEach { assertTrue(it, File(context.cacheDir, it).isFile) }
        instrumentation.addResults(Bundle().apply { putInt("seed_pid", Process.myPid()) })
    }

    @Test fun actualApplicationCleansOldCacheAndPreservesRecoveryAndUserFiles() {
        guard()
        val old = context.getSharedPreferences("qa_staging_startup", 0).getInt("old_pid", -1)
        assertTrue(old > 0)
        assertNotEquals(old, Process.myPid())
        names.forEach { assertFalse(it, File(context.cacheDir, it).exists()) }
        listOf(durable(), acquired(), unrelated()).forEach { assertEquals("synthetic startup fixture", it.readText()) }
        assertTrue(DatabaseStartupGate.status(context).ready)
        listOf(durable(), acquired(), unrelated()).forEach { check(it.delete()) }
        durable().parentFile!!.delete(); acquired().parentFile!!.delete()
        context.getSharedPreferences("qa_staging_startup", 0).edit().clear().commit()
        instrumentation.addResults(Bundle().apply { putInt("cleaned_pid", Process.myPid()) })
    }
}
