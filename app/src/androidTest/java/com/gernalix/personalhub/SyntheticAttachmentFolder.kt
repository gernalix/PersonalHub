package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.HubPhotoMediaStore
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.capsules.backup.BackupExportSettings
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import android.net.Uri
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/** Request a real SAF grant from DocumentsUI only on a blank, dedicated QA guest. */
private fun grantFolder(context: Context, folderName: String) {
    check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
    val transfer = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
    check(!transfer.contains("tree_uri") && context.contentResolver.persistedUriPermissions.isEmpty())
    val authority = "com.android.externalstorage.documents"
    val id = "primary:Documents/$folderName"
    val initial = DocumentsContract.buildDocumentUri(authority, id)
    val expected = DocumentsContract.buildTreeDocumentUri(authority, id)
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    val received = CountDownLatch(1)
    check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(context).ready)
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { activity ->
            activity.activityResultRegistry.register("synthetic-saf", ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri == expected) {
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    context.contentResolver.takePersistableUriPermission(expected, flags)
                    check(transfer.edit().putString("tree_uri", expected.toString()).commit())
                }
                received.countDown()
            }.launch(initial)
        }
        check(device.wait(Until.hasObject(By.text(folderName)), 20_000))
        fun choose(label: String) {
            requireNotNull(device.wait(Until.findObject(By.text(Pattern.compile(label, Pattern.CASE_INSENSITIVE))), 15_000)).click()
        }
        choose("Use this folder")
        choose("Allow")
        check(received.await(45, TimeUnit.SECONDS))
        check(transfer.getString("tree_uri", null) == expected.toString())
        val folder = requireNotNull(DocumentFile.fromTreeUri(context, expected))
        check(folder.canWrite() && folder.listFiles().isEmpty())
    }
}

class SyntheticStorageFixture {
    @Test fun provideScopedExportDestination() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("syntheticSaf") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val sales = app.packageName == "com.gernalix.personalhub.qa"
        check(sales || app.packageName == "com.gernalix.personalhub.qa84")
        val slot = requireNotNull(InstrumentationRegistry.getArguments().getString("slot")?.toIntOrNull())
        check(slot in 1..50)
        val folder = if (sales) "PersonalHubSoldiQA" else "PersonalHubQA-AutoExport"
        grantFolder(app, "$folder-$slot")
        // Empty, disposable QA folder. The recipient workflow has separate
        // encrypted round-trip coverage, this test reads synthetic ZIP members.
        BackupExportSettings.setEncryptionEnabled(app, false)
        if (!sales && InstrumentationRegistry.getArguments().getString("seedProfiles") == "true") {
            seed(app)
        }
    }

    private fun seed(app: Context) {
        val db = PersonalHubDatabase.get(app).openHelper.writableDatabase
        for (table in listOf("contacts", "sessions", "places", "substances", "word_entries", "people_photos")) {
            db.query("SELECT COUNT(*) FROM $table").use { check(it.moveToFirst() && it.getInt(0) == 0) }
        }
        db.beginTransaction()
        try {
            db.execSQL("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(1,'qa-contact',1,1)")
            db.execSQL("INSERT INTO sessions(id,title,start_ms,end_ms,created_at_ms,updated_at_ms,canonical_id) " +
                "VALUES(1,'Timer QA',1000,2000,1,1,'qa-session')")
            db.execSQL("INSERT INTO places(uuid,nickname,created_at,updated_at,archived) VALUES('qa-place','Place QA',1,1,0)")
            db.execSQL("INSERT INTO substances(id,name,canonical_name,canonical_id,type,stock_current,stock_unit," +
                "dose_per_intake,dose_unit,daily_frequency,start_epoch_day,forever,archived,prn) " +
                "VALUES(1,'Example','example','qa-substance','farmaco',1,'mg',1,'mg',1,1,1,0,0)")
            db.execSQL("INSERT INTO wordpulse_sessions(id,started_at_utc_ms) VALUES('qa-word',1)")
            db.execSQL("INSERT INTO word_entries(id,original_word,normalized_word,created_at_utc_ms,session_id) " +
                "VALUES(1,'Test','test',1,'qa-word')")
            for (index in 1..37) {
                val reference = "hubphoto:" + java.util.UUID.randomUUID()
                val bytes = ByteArray(1024) { (it + index).toByte() }
                db.execSQL("INSERT INTO contact_fields(id,contact_id,field_type,value,added_at,position,is_primary) " +
                    "VALUES(?,1,'photo',?,1,?,0)", arrayOf<Any>(index, reference, index - 1))
                db.execSQL("INSERT INTO people_photos(field_id,contact_id,reference,mime_type,bytes,sha256,created_at) " +
                    "VALUES(?,1,?,'image/jpeg',?,?,1)", arrayOf<Any>(index, reference, bytes, HubPhotoMediaStore.sha256(bytes)))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}

/** Inspect the last published backup, never the application's own live database. */
internal fun readAutomaticProfile(context: Context, target: File): File {
    val prefs = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
    val folder = requireNotNull(DatabaseVault.folder(context))
    check(folder == prefs.getString("bundle_export_folder", null))
    val source = Uri.parse(requireNotNull(prefs.getString("bundle_export_document", null)))
    val archive = File.createTempFile("automatic-profile-", ".zip", context.cacheDir)
    try {
        context.contentResolver.openInputStream(source).use { input ->
            archive.outputStream().use { requireNotNull(input).copyTo(it) }
        }
        DatabaseBackupBundle.open(context, archive, 256_000_000L, 200).use { bundle ->
            val member = "profiles/${bundle.metadata.activeProfileId}.db"
            bundle.members.getValue(member).copyTo(target, overwrite = true)
        }
        return target
    } finally { archive.delete() }
}

/** Move only the last receipt into the past between independent synthetic edits.
 * Keep the fingerprint, generation, real WorkManager scheduling and SAF write intact.
 */
internal fun advanceSyntheticInterval(context: Context) {
    if (InstrumentationRegistry.getArguments().getString("syntheticSaf") != "true") return
    check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
    val prefix = when (context.packageName) {
        "com.gernalix.personalhub.qa" -> "PersonalHubSoldiQA"
        "com.gernalix.personalhub.qa84" -> "PersonalHubQA-AutoExport"
        else -> error("Expected an isolated QA package")
    }
    val folder = Uri.parse(requireNotNull(DatabaseVault.folder(context)))
    check(folder.authority == "com.android.externalstorage.documents")
    check(DocumentsContract.getTreeDocumentId(folder).matches(Regex("primary:Documents/$prefix-[0-9]{1,2}")))
    val prefs = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
    if (prefs.getString("bundle_export_folder", null) == folder.toString()) {
        check(prefs.edit().putLong("bundle_exported_at", 1L).commit())
    }
}
