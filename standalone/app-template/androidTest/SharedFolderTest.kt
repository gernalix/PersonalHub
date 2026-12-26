package com.gernalix.qa

import android.content.Intent
import android.net.Uri
import android.os.Build
import java.io.File
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.os.SystemClock
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.common.backup.BackupOwner
import com.gernalix.common.backup.BackupProtectionMode
import com.gernalix.common.backup.RestoreAction
import com.gernalix.common.settings.SettingsActivity
import com.gernalix.common.storage.ProfileDocuments
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runs in each independent application sandbox on one disposable Android 15 runner. */
@RunWith(AndroidJUnit4::class)
class SharedFolderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val engine = (app as BackupOwner).backups
    private val root = "primary:Documents/IndependentTest"
    private val authority = "com.android.externalstorage.documents"

    private fun screenshot(device: UiDevice, label: String) {
        val dir = File(app.cacheDir, "review")
        check(dir.isDirectory || dir.mkdirs())
        val file = File(dir, label + ".png")
        assertTrue(device.takeScreenshot(file) && file.length() > 4096L)
    }

    private fun verifiedStatus() {
        val activity = Intent(app, SettingsActivity::class.java).setAction(app.packageName + ".BACKUP_SETTINGS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<SettingsActivity>(activity).use {
            val device = UiDevice.getInstance(instrumentation)
            assertTrue(device.wait(Until.hasObject(By.textStartsWith("Last verified ")), 15000))
            assertTrue(device.hasObject(By.text("IndependentTest")))
            SystemClock.sleep(200)
            check(device.currentPackageName == app.packageName)
            screenshot(device, "23-verified")
        }
    }

    private fun chooseTree(): Uri {
        val device = UiDevice.getInstance(instrumentation)
        val accepted = CountDownLatch(1)
        var selected: Uri? = null
        ActivityScenario.launch(SettingsActivity::class.java).use { activity ->
            activity.onActivity {
                val registration = it.activityResultRegistry.register("synthetic-folder", ActivityResultContracts.OpenDocumentTree()) { uri ->
                    selected = uri
                    accepted.countDown()
                }
                registration.launch(DocumentsContract.buildDocumentUri(authority, root))
            }
            fun click(label: String) {
                val button = device.wait(Until.findObject(By.text(Pattern.compile(label, Pattern.CASE_INSENSITIVE))), 12000)
                assertNotNull("Missing system picker action " + label, button)
                if (label == "Use this folder" && InstrumentationRegistry.getArguments().getString("second") == "false") {
                    SystemClock.sleep(200)
                    screenshot(device, "24-tree")
                }
                requireNotNull(button).click()
            }
            click("Use this folder")
            click("Allow")
            assertTrue("No tree grant returned", accepted.await(15, TimeUnit.SECONDS))
            val tree = requireNotNull(selected)
            assertEquals(authority, tree.authority)
            assertEquals(root, DocumentsContract.getTreeDocumentId(tree))
            // The picker grant belongs to the activity until the app persists it.
            engine.configureFolder(tree)
        }
        val tree = requireNotNull(selected)
        assertTrue(app.contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isReadPermission && it.isWritePermission
        })
        return tree
    }

    private fun documents(tree: Uri): Map<String, Uri> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root)
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID)
        return requireNotNull(app.contentResolver.query(children, columns, null, null, null)).use { rows ->
            buildMap {
                while (rows.moveToNext()) put(rows.getString(0), DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(1)))
            }
        }
    }

    private fun bytes(file: Uri) = requireNotNull(app.contentResolver.openInputStream(file)).use { it.readBytes() }

    @Test fun verifiedCopiesDoNotCrossApplications() {
        check(app.packageName.endsWith(".qa"))
        check(InstrumentationRegistry.getArguments().getString("synthetic") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.MODEL.contains("sdk", true))
        assertNull(engine.status().folder)
        assertEquals(BackupProtectionMode.ENCRYPTED, engine.status().choice.mode)
        assertFalse(engine.status().monitoring)
        val tree = chooseTree()
        val others = documents(tree).mapValues { bytes(it.value) }
        val second = InstrumentationRegistry.getArguments().getString("second") == "true"
        assertEquals(second, others.isNotEmpty())
        assertTrue(engine.status().accessible)
        assertFalse("Missing key must not downgrade", engine.exportNow())
        assertEquals(others.keys, documents(tree).keys)
        val store = engine.profiles
        val initial = store.profiles()
        for (uri in documents(tree).values) {
            assertThrows(Exception::class.java) { engine.restore(uri, RestoreAction.ALL_PROFILES, initial.active.id, null) }
            assertEquals(initial, store.profiles())
        }
        val original = ByteArray(320000) { (it * 127).toByte() }
        val document = store.change(initial.active.id, "Attach fixture") {
            ProfileDocuments.add(this, "sample.bin", "application/octet-stream", original.inputStream())
        }
        store.create("Local copy", cloneActive = true)
        val earliest = System.currentTimeMillis()
        engine.encryption(false)
        val until = SystemClock.elapsedRealtime() + 45000
        while (engine.status().lastSuccessAtMs == null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(250)
        assertNotNull("Automatic copy did not run: " + engine.status().error, engine.status().lastSuccessAtMs)
        repeat(3) { assertTrue("Manual publication failed", engine.exportNow()) }
        val receipt = app.getSharedPreferences("local_transfer", 0).all.getValue("committed_at_ms")
        assertTrue(receipt is Long && receipt in earliest..System.currentTimeMillis())
        assertTrue(requireNotNull(engine.status().lastSuccessAtMs) in earliest..System.currentTimeMillis())
        val files = documents(tree)
        others.forEach { (name, data) -> assertArrayEquals(data, bytes(files.getValue(name))) }
        val own = files.filterKeys { it.startsWith(app.packageName + "-copy-") && it.endsWith(".bundle.zip") }
        assertTrue("Expected retention of verified copies", own.size in 2..3)
        assertEquals(files.size, own.size + others.size)
        val expected = store.profiles()
        store.create("After backup")
        engine.restore(own.values.first(), RestoreAction.ALL_PROFILES, expected.active.id, null)
        assertEquals(expected.all, store.profiles().all)
        store.undoReplacement()
        assertEquals(3, store.profiles().all.size)
        val secret = MlKem768X25519Identity.new()
        engine.recipient(secret.recipient().encodeToString())
        engine.encryption(true)
        assertTrue("Encrypted publication failed", engine.exportNow())
        verifiedStatus()
        val encrypted = documents(tree).filterKeys {
            it.startsWith(app.packageName + "-copy-") && it.endsWith(".bundle.age")
        }.values.first()
        val known = store.profiles()
        val wrong = MlKem768X25519Identity.new().encodeToString()
        assertThrows(Exception::class.java) {
            engine.restore(encrypted, RestoreAction.ALL_PROFILES, known.active.id, wrong)
        }
        assertEquals(known, store.profiles())
        store.create("After protected copy")
        engine.restore(encrypted, RestoreAction.ALL_PROFILES, known.active.id, secret.encodeToString())
        assertEquals(known.all, store.profiles().all)
        store.read(known.active.id) {
            val (restored, temporary) = ProfileDocuments.extract(this, document.id, app.cacheDir)
            try {
                assertEquals(document, restored)
                assertArrayEquals(original, temporary.readBytes())
            } finally { temporary.delete() }
        }
        others.forEach { (name, data) -> assertArrayEquals(data, bytes(documents(tree).getValue(name))) }
        app.contentResolver.releasePersistableUriPermission(tree,
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertFalse(engine.status().accessible)
        assertFalse(engine.exportNow())
        assertEquals(known.all, store.profiles().all)
        engine.configureFolder(null)
        assertNull(engine.status().folder)
    }
}
