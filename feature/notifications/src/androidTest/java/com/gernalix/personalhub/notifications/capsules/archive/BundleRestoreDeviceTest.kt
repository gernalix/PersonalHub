package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Activity
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.personalhub.core.database.*
import com.gernalix.personalhub.core.database.capsules.backup.*
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kage.crypto.mlkem.MlKem768X25519Identity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private const val QA = "bundle_device_qa"
private const val PACKAGE = "com.gernalix.personalhub.notifications.test"
private fun Context.qa() = getSharedPreferences(QA, Context.MODE_PRIVATE)

/** Test-only equivalent of the production Application's early recovery sequence. */
class BundleRecoveryTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        check(packageName == PACKAGE)
        val hadPending = BundleRestoreCoordinator.hasPending(this)
        val phase = if (hadPending) JSONObject(File(noBackupFilesDir, "bundle-restore/pending.json").readText()).getString("phase") else "none"
        NotificationsArchiveBackup.install()
        val recovered = runCatching {
            BundleRestoreCoordinator.recover(this, NotificationsArchiveBackup)
            DatabaseVault.recoverInterruptedImport(this)
            DatabaseVault.ensureStartupReady(this)
        }.getOrDefault(false)
        DatabaseStartupGate.onApplicationStartupChecked(this, recovered)
        qa().edit().putBoolean("startup_had_pending", hadPending).putString("startup_phase", phase)
            .putBoolean("startup_recovered", recovered).commit()
    }
}
private object FixtureSelection {
    var result: Uri? = null
    var latch = CountDownLatch(1)
}
class BundleFixturePickerActivity : Activity() {
    private var requested = false
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        check(packageName == PACKAGE)
        requested = state?.getBoolean("requested") == true
        if (intent.getBooleanExtra("selectFixture", false)) setContentView(android.widget.TextView(this).apply {
            text = "Preparing the bundle test photo"
        })
    }
    override fun onSaveInstanceState(state: Bundle) {
        state.putBoolean("requested", requested)
        super.onSaveInstanceState(state)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !intent.getBooleanExtra("selectFixture", false)) requestPicker()
    }
    internal fun requestPicker() {
        if (requested) return
        requested = true
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/png")
            .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
            .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 41)
    }
    @Deprecated("Test fixture uses the platform result callback")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == 41) {
            FixtureSelection.result = data?.data?.takeIf { result == RESULT_OK }
            FixtureSelection.result?.let { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            FixtureSelection.latch.countDown(); finish()
        }
    }
}

@RunWith(AndroidJUnit4::class)
class BundleRestoreDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext.also { check(it.packageName == PACKAGE) }
    private fun event(key: String) = JSONObject().put("package", "fixture.app").put("key", key)
        .put("text", key).put("captured", "2026-11-14T10:00:00Z")
    private fun setMain(value: String) = PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
        "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES('device_bundle',?)", arrayOf(value))
    private fun value(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
        it.rawQuery("SELECT json FROM hub_preferences WHERE namespace='device_bundle'", null).use { c -> assertTrue(c.moveToFirst()); c.getString(0) }
    }
    private fun inactive(id: String) = File(context.filesDir, "database-profiles/$id/${PersonalHubDatabase.DB_NAME}")
    private fun clearAcquiredAndSet(file: File, value: String) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
        it.execSQL("UPDATE hub_preferences SET json=? WHERE namespace='device_bundle'", arrayOf(value))
        it.execSQL("UPDATE places SET photo_uri=NULL")
        it.execSQL("DELETE FROM hub_resources WHERE id='bundle-document'")
    }
    private fun fixtureBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        return java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
    }
    private fun reset() {
        DatabaseGate.resume(); PersonalHubDatabase.closeInstance()
        ArchiveStore.get(context).close()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        for (name in listOf("personalhub_profiles", "personalhub_transfer", QA)) context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "database-profiles").deleteRecursively()
        File(context.filesDir, "restored-attachments").deleteRecursively()
        File(context.noBackupFilesDir, "bundle-restore").deleteRecursively()
        File(context.noBackupFilesDir, "notifications.sqlite").delete()
        File(context.noBackupFilesDir, "notifications.sqlite.pre-restore").delete()
        File(context.filesDir, "bundle-qa-awaiting-kill").delete()
        DatabaseStartupGate.onApplicationStartupChecked(context, false)
        NotificationsArchiveBackup.install()
    }

    /** Keep DocumentsUI in this instrumentation's own accessibility session. */
    private fun selectTestImage(launch: Intent) {
        check(context.packageName == PACKAGE && Build.VERSION.SDK_INT == 35)
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.MODEL.contains("sdk", true))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        if (!device.isScreenOn) device.wakeUp()
        val keyguard = requireNotNull(context.getSystemService(android.app.KeyguardManager::class.java))
        fun window(): String = when (device.currentPackageName) {
            PACKAGE -> "host"
            "com.android.launcher3", "com.google.android.apps.nexuslauncher" -> "home"
            "com.android.intentresolver", "com.android.settings", "com.android.provision" -> "setup"
            "com.android.packageinstaller", "com.google.android.packageinstaller" -> "install"
            "com.android.systemui" -> "system"
            "android" -> "dialog"
            "com.android.permissioncontroller", "com.google.android.permissioncontroller" -> "permission"
            "com.android.documentsui", "com.google.android.documentsui" -> "picker"
            null -> "none"
            else -> "other"
        }
        device.waitForIdle()
        check(!keyguard.isKeyguardLocked) { "Bundle fixture guest locked" }
        val first = instrumentation.startActivitySync(launch.setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER).putExtra("selectFixture", true)) as BundleFixturePickerActivity
        // A configuration change can replace the instance returned by startActivitySync.
        // Resolve the current resumed window and open the system picker in the same main-loop turn.
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
        var opened = false
        var state = "unknown"
        do {
            instrumentation.runOnMainSync {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                val current = monitor.getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<BundleFixturePickerActivity>().singleOrNull()
                state = monitor.getLifecycleStageOf(first)?.name ?: "unknown"
                if (current != null && current.hasWindowFocus() && !current.isFinishing && !current.isDestroyed) {
                    current.requestPicker()
                    opened = true
                }
            }
            if (!opened) android.os.SystemClock.sleep(100)
        } while (!opened && android.os.SystemClock.elapsedRealtime() < deadline)
        check(opened) { "Bundle host window=" + window() + " state=" + state + " locked=" + keyguard.isKeyguardLocked }
        val pickers = Pattern.compile("com\\.(?:google\\.)?android\\.documentsui")
        check(device.wait(Until.hasObject(By.pkg(pickers)), 30_000)) { "Bundle picker window=" + window() }
        val name = Pattern.compile("PH-bundle-fixture-${Process.myPid()}(?:\\.png)?(?:,.*)?", Pattern.CASE_INSENSITIVE)
        fun image(timeout: Long) = device.wait(Until.findObject(By.pkg(pickers).text(name)), timeout)
            ?: device.findObject(By.pkg(pickers).desc(name))
        val item = image(8_000) ?: run {
            val drawer = Pattern.compile("Show roots|Open navigation drawer|Show navigation drawer")
            checkNotNull(device.wait(Until.findObject(By.pkg(pickers).desc(drawer)), 10_000)) {
                "Missing DocumentsUI roots. Bundle picker window=" + window()
            }.click()
            checkNotNull(device.wait(Until.findObject(By.pkg(pickers).text("Downloads")), 10_000)) {
                "Missing DocumentsUI downloads. Bundle picker window=" + window()
            }.click()
            checkNotNull(image(20_000)) { "Missing owned PNG. Bundle picker window=" + window() }
        }
        check(item.isEnabled)
        item.click()
    }

    /** Phase A opens a real persistable Android document grant. */
    @Test fun prepareAndRestoreRealOwners() {
        reset()
        val mode = InstrumentationRegistry.getArguments().getString("restore_mode", "commit")
        require(mode in setOf("commit", "pending"))
        val bytes = fixtureBytes()
        val source = requireNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "PH-bundle-fixture-${Process.myPid()}.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        context.contentResolver.openOutputStream(source)!!.use { it.write(bytes) }
        context.contentResolver.update(source, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        FixtureSelection.result = null; FixtureSelection.latch = CountDownLatch(1)
        val launch = Intent(context, BundleFixturePickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (InstrumentationRegistry.getArguments().getString("selectFixture") == "true") selectTestImage(launch)
        else context.startActivity(launch)
        assertTrue("Select the PH-bundle-fixture image in DocumentsUI", FixtureSelection.latch.await(150, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val selected = requireNotNull(FixtureSelection.result)
        assertTrue(FinanceAttachmentBackup.isGrantedSource(context, selected))
        assertArrayEquals(bytes, requireNotNull(context.contentResolver.openInputStream(selected)).use { it.readBytes() })
        setMain("backup main")
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        sql.execSQL("INSERT INTO places(uuid,nickname,photo_uri,created_at,updated_at,archived) VALUES('bundle-place','QA place',?,1,2,0)", arrayOf(selected.toString()))
        sql.execSQL("INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('bundle-document','saf_document','QA document',?,1,1,2)", arrayOf(selected.toString()))
        val other = DatabaseProfiles.create(context, "Backup other", DatabaseProfileInitMode.CLONE_CURRENT)
        val store = ArchiveStore.get(context)
        val message = JSONObject().put("text", "backup notification").put("timestamp", "2026-11-14T10:00:00Z")
            .put("sender", JSONObject().put("name", "QA sender").put("key", "qa-sender"))
        val note = event("backup notification").put("title", "QA sender").put("user", 0).put("shortcut", "qa-thread")
            .put("messaging", true).put("posted", "2026-11-14T10:00:00Z").put("messages", JSONArray().put(message))
        val icon = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        store.append(note, "POSTED", visuals = listOf(CapturedVisual("large_icon", icon)))
        icon.recycle(); store.normalizePending()
        val conversations = ConversationsStore(store)
        val conversation = conversations.conversations().single()
        conversations.map("personal", "qa-person", "conversation", conversation.id, true)
        val zip = DatabaseVault.prepareDatabaseBundle(context)
        try {
            val identity = MlKem768X25519Identity.new() // Ephemeral test-only key, never persisted/logged.
            zip.inputStream().use { input ->
                BackupFileProtection.prepare(context, input, BackupProtectionMode.ENCRYPTED, identity.recipient().encodeToString()).use { encrypted ->
                    encrypted.file.inputStream().use { cipher ->
                        BackupFileProtection.decrypt(context, cipher, identity.encodeToString(), 100_000_000).use { plain ->
                            DatabaseBackupBundle.open(context, plain.file, 100_000_000, 50).use { bundle ->
                                assertEquals(4, bundle.metadata.attachments.size)
                                clearAcquiredAndSet(inactive(other.id), "current other")
                                setMain("current main")
                                sql.execSQL("UPDATE places SET photo_uri=NULL")
                                sql.execSQL("DELETE FROM hub_resources WHERE id='bundle-document'")
                                DatabaseProfiles.rename(context, other.id, "Current other")
                                store.append(event("current notification"), "POSTED")
                                // The destination no longer has access to the original document.
                                context.contentResolver.releasePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                context.contentResolver.delete(source, null, null)
                                context.qa().edit().putString("mode", mode).putInt("phase_a_pid", Process.myPid())
                                    .putString("other", other.id).putString("conversation", conversation.id)
                                    .putString("source_uri", selected.toString()).commit()
                                val owner = if (mode == "commit") NotificationsArchiveBackup else object : AuxiliaryDatabaseRestore by NotificationsArchiveBackup {
                                    override fun restoreSnapshot(context: Context, snapshot: File) {
                                        FileOutputStream(File(context.filesDir, "bundle-qa-awaiting-kill")).use { output -> output.write("READY".toByteArray()); output.fd.sync() }
                                        CountDownLatch(1).await(150, TimeUnit.SECONDS)
                                        throw IllegalStateException("Planned process interruption was not delivered")
                                    }
                                }
                                BundleRestoreCoordinator.restore(context, bundle, owner)
                                assertEquals("commit", mode)
                                assertTrue(BundleRestoreCoordinator.hasPending(context))
                                assertFalse(DatabaseStartupGate.status(context).ready)
                                assertEquals("backup main", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
                                assertEquals(1, store.query().size)
                            }
                        }
                    }
                }
            }
        } finally { zip.delete() }
    }

    /** Phase B runs in a fresh process; the test Application has already executed recovery. */
    @Test fun freshProcessVerifiesRecoveryAndRebackup() {
        assertNotEquals(context.qa().getInt("phase_a_pid", -1), Process.myPid())
        assertTrue(context.qa().getBoolean("startup_had_pending", false))
        assertTrue(context.qa().getBoolean("startup_recovered", false))
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertTrue(DatabaseStartupGate.status(context).ready)
        val mode = requireNotNull(context.qa().getString("mode", null))
        assertEquals(if (mode == "commit") "committed" else "pending", context.qa().getString("startup_phase", null))
        val other = requireNotNull(context.qa().getString("other", null))
        assertEquals(if (mode == "commit") "backup main" else "current main", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
        assertEquals(if (mode == "commit") "backup main" else "current other", value(inactive(other)))
        assertEquals(if (mode == "commit") "Backup other" else "Current other", DatabaseProfiles.list(context).first { it.id == other }.name)
        val store = ArchiveStore.get(context)
        assertEquals(if (mode == "commit") 1 else 2, store.query().size)
        val conversations = ConversationsStore(store)
        val conversation = requireNotNull(context.qa().getString("conversation", null))
        assertEquals(listOf("qa-person"), conversations.linked("personal", "conversation", conversation))
        assertTrue(conversations.messages().any { it.text == "backup notification" })
        val visual = store.query().first { it.snapshot.has("visuals") }.snapshot.getJSONObject("visuals").getString("large_icon")
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(store.visual(visual)!!, 0, store.visual(visual)!!.size)
        assertEquals(Color.BLUE, bitmap.getPixel(0, 0)); bitmap.recycle()
        val zip = DatabaseVault.prepareDatabaseBundle(context)
        try {
            DatabaseBackupBundle.open(context, zip, 100_000_000, 50).use { bundle ->
                assertEquals(if (mode == "commit") 4 else 0, bundle.metadata.attachments.size)
                if (mode == "commit") {
                    val sql = PersonalHubDatabase.get(context).openHelper.readableDatabase
                    val uri = sql.query("SELECT value,persistedPermission FROM hub_resources WHERE id='bundle-document'").use {
                        assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(1)); Uri.parse(it.getString(0))
                    }
                    context.contentResolver.openInputStream(uri)!!.use { assertArrayEquals(fixtureBytes(), it.readBytes()) }
                    assertNotEquals(context.qa().getString("source_uri", null), uri.toString())
                }
            }
        } finally { zip.delete() }
        // Only this standalone test package's synthetic data is retired.
        PersonalHubDatabase.closeInstance(); store.close()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        File(context.filesDir, "database-profiles").deleteRecursively()
        File(context.filesDir, "restored-attachments").deleteRecursively()
        File(context.noBackupFilesDir, "bundle-restore").deleteRecursively()
        File(context.filesDir, "bundle-qa-awaiting-kill").delete()
        File(context.noBackupFilesDir, "notifications.sqlite").delete()
        File(context.noBackupFilesDir, "notifications.sqlite.pre-restore").delete()
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
    }
}
