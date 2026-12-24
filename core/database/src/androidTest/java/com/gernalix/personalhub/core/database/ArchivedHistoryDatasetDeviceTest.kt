package com.gernalix.personalhub.core.database

import android.os.Build
import android.os.SystemClock
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistory
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import java.io.File
import java.security.MessageDigest
import kage.crypto.mlkem.MlKem768X25519Identity
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit private dataset rehearsal, isolated emulator package only. No private values in proof. */
@RunWith(AndroidJUnit4::class)
class ArchivedHistoryDatasetDeviceTest {
    /** Create fresh, synthetic inputs only in the dedicated emulator package. */
    @Test fun stageSyntheticSessionArchive() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("syntheticHistory") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT == 35)
        check(context.packageName == "com.gernalix.personalhub.core.database.test.qa71")
        check(!context.getDatabasePath(PersonalHubDatabase.DB_NAME).exists())
        val fixture = File(context.filesDir, "history-archive-fixture.db")
        check(!fixture.exists())
        val archive = PersonalHubDatabase.openStaging(context, fixture.absolutePath)
        try {
            val db = archive.openHelper.writableDatabase
            db.beginTransaction()
            try {
                for (n in 1..160) {
                    val id = "qa-event-$n"
                    val rowKey = "session-$n"
                    val timestamp = 1_700_000_000_000L + n * 1000L
                    val before = JSONObject().put("title", "Previous $n")
                    val after = JSONObject().put("title", "Synthetic timer $n")
                    val event = JSONObject().put("format_version", 1).put("event_id", id)
                        .put("timestamp_ms", timestamp).put("table", "sessions").put("operation", "update")
                        .put("row_key", rowKey).put("before", before).put("after", after)
                    check(ArchivedHistoryStore.preserveEvent(db, event))
                    db.execSQL(
                        "INSERT INTO hub_git_history_index(id,occurred_at,author,source,table_name,operation," +
                            "row_key,changed_columns,history_path,commit_sha,display_before,display_after) " +
                            "VALUES(?,?,'qa','fixture','sessions','UPDATE',?,'title','fixture','sha',?,?)",
                        arrayOf<Any?>(id, timestamp, rowKey, before.toString(), after.toString()),
                    )
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { check(it.moveToFirst() && it.getInt(0) == 0) }
        } finally { archive.close() }
        check(fixture.isFile && fixture.length() > 0L)
    }

    @Test fun preservedDatasetReadsSearchesAndSurvivesEncryptedSnapshotRecovery() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.core\\.database\\.test\\.qa[0-9]+")))
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit dataset rehearsal required", args.getString("history_archive_dataset") == "true")
        val expectedHash = requireNotNull(args.getString("history_archive_sha256"))
        check(expectedHash.matches(Regex("[a-f0-9]{64}")))
        val expectedCount = requireNotNull(args.getString("history_archive_count")).toInt()
        check(expectedCount in 1..200_000)
        val fixture = File(context.filesDir, "history-archive-fixture.db")
        val proofFile = File(context.filesDir, "history-dataset-proof.json")
        val proof = JSONObject().put("status", "RUNNING").put("phase", "input")
            .put("expected_events", expectedCount).put("verified_events", 0)
            .put("key_source", "ephemeral synthetic test identity; not vault custody")
        fun progress(phase: String) { proof.put("phase", phase); proofFile.writeText(proof.toString()) }
        var snapshot: File? = null
        var ownedDatabase = false
        var ownedFixture = false
        try {
            check(fixture.isFile && fixture.length() <= 512L * 1024 * 1024)
            check(hash(fixture) == expectedHash)
            ownedFixture = true
            proof.put("input_sha256", expectedHash)
            check(!File(context.noBackupFilesDir, "git-data.enc").exists())
            PersonalHubDatabase.closeInstance()
            check(!context.getDatabasePath(PersonalHubDatabase.DB_NAME).exists()) { "Dedicated QA database already exists" }
            val live = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
            check(live.parentFile!!.isDirectory || live.parentFile!!.mkdirs())
            check(live.createNewFile())
            ownedDatabase = true
            fixture.inputStream().use { input -> live.outputStream().use { input.copyTo(it) } }
            check(hash(live) == expectedHash)
            check(fixture.delete()) // Agent-owned staged copy; the verified Fedora original remains.
            progress("open_android_database")
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            check(count(db, ArchivedHistoryStore.EVENTS) == expectedCount)
            check(count(db, "hub_git_history_index") == expectedCount)
            val baseline = archiveDigest(db)
            val ids = db.query("SELECT event_id FROM ${ArchivedHistoryStore.EVENTS} ORDER BY event_id").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            progress("read_all_details")
            val readingStarted = SystemClock.elapsedRealtime()
            ids.forEachIndexed { index, id ->
                val archived = requireNotNull(ArchivedHistoryStore.event(db, id))
                val detail = GitHistory.detail(context, id)
                check(detail.item.id == id)
                check(detail.before?.let(::JSONObject)?.toString() == archived.optJSONObject("before")?.toString())
                check(detail.after?.let(::JSONObject)?.toString() == archived.optJSONObject("after")?.toString())
                if ((index + 1) % 100 == 0 || index + 1 == ids.size) {
                    proof.put("verified_events", index + 1)
                    progress("read_all_details")
                }
            }
            proof.put("all_details_ms", SystemClock.elapsedRealtime() - readingStarted)
            progress("query_pages")
            val timings = JSONObject()
            for (module in listOf("global", "timer", "places", "substances", "people", "soldi", "hub")) {
                val filter = HistoryQueryCapsule.Filter(modules = if (module == "global") null else setOf(module))
                val started = SystemClock.elapsedRealtimeNanos()
                val first = HistoryQueryCapsule.page(db, filter, limit = 50)
                timings.put(module + "_first_ms", (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0)
                check(first.groups.size <= 50)
                if (first.next != null) {
                    val second = HistoryQueryCapsule.page(db, filter, first.next, limit = 50)
                    check(second.groups.size <= 50)
                    check(first.groups.map { it.key }.toSet().intersect(second.groups.map { it.key }.toSet()).isEmpty())
                }
            }
            proof.put("page_timings", timings)
            val searchToken = db.query("SELECT display_after FROM hub_git_history_index WHERE table_name='sessions' AND display_after IS NOT NULL ORDER BY occurred_at DESC").use { cursor ->
                var token: String? = null
                while (token == null && cursor.moveToNext()) {
                    val title = JSONObject(cursor.getString(0)).optString("title")
                    token = Regex("[\\p{L}]{3,}").find(title)?.value
                }
                requireNotNull(token) { "No suitable Timer search fixture" }
            }
            val search = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("timer"), query = searchToken), limit = 50)
            check(search.groups.isNotEmpty() && search.groups.size <= 50)
            proof.put("search_verified", true)
            progress("snapshot_encrypt_recover")
            val capturedSnapshot = DatabaseVault.backupCurrent(context)
            snapshot = capturedSnapshot
            DatabaseVault.validate(context, capturedSnapshot)
            val snapshotHash = hash(capturedSnapshot)
            val identity = MlKem768X25519Identity.new()
            capturedSnapshot.inputStream().use { input ->
                BackupFileProtection.prepare(context, input, BackupProtectionMode.ENCRYPTED, identity.recipient().encodeToString()).use { encrypted ->
                    check(encrypted.file.readBytesPrefix(4).decodeToString() == "age-")
                    encrypted.file.inputStream().use { cipher ->
                        BackupFileProtection.decrypt(context, cipher, identity.encodeToString(), capturedSnapshot.length()).use { restored ->
                            check(hash(restored.file) == snapshotHash)
                            DatabaseVault.validate(context, restored.file)
                            val independent = PersonalHubDatabase.openTemporary(context, restored.file.absolutePath)
                            try {
                                val recovered = independent.openHelper.writableDatabase
                                check(count(recovered, ArchivedHistoryStore.EVENTS) == expectedCount)
                                check(count(recovered, "hub_git_history_index") == expectedCount)
                                check(archiveDigest(recovered) == baseline)
                                check(HistoryQueryCapsule.page(recovered, HistoryQueryCapsule.Filter(), limit = 50).groups.isNotEmpty())
                            } finally { independent.close() }
                        }
                    }
                }
            }
            proof.put("snapshot_sha256", snapshotHash).put("encrypted_snapshot_roundtrip", true)
                .put("independent_room_recovery", true).put("status", "PASS")
            progress("complete")
        } catch (error: Throwable) {
            proof.put("status", "FAIL").put("error_type", error.javaClass.simpleName)
            proofFile.writeText(proof.toString())
            // Dataset exceptions can contain personal values. Keep only phase/type/counts.
            throw AssertionError("Private historical dataset verification failed in " + proof.getString("phase"))
        } finally {
            snapshot?.delete()
            PersonalHubDatabase.closeInstance()
            if (ownedDatabase) context.deleteDatabase(PersonalHubDatabase.DB_NAME)
            if (ownedFixture) fixture.delete()
        }
    }

    private fun count(db: SupportSQLiteDatabase, table: String): Int = db.query("SELECT count(*) FROM $table").use {
        check(it.moveToFirst()); it.getInt(0)
    }

    private fun archiveDigest(db: SupportSQLiteDatabase): String {
        val hash = MessageDigest.getInstance("SHA-256")
        db.query("SELECT event_id,sha256 FROM ${ArchivedHistoryStore.EVENTS} ORDER BY event_id").use { cursor ->
            while (cursor.moveToNext()) repeat(2) { column -> hash.update(cursor.getString(column).toByteArray()); hash.update(0.toByte()) }
        }
        return hex(hash.digest())
    }

    private fun hash(file: File): String = MessageDigest.getInstance("SHA-256").also { hash ->
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val size = input.read(buffer); if (size < 0) break; hash.update(buffer, 0, size) }
        }
    }.digest().let(::hex)

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun File.readBytesPrefix(size: Int): ByteArray = inputStream().use { input -> ByteArray(size).also { check(input.read(it) == size) } }
}
