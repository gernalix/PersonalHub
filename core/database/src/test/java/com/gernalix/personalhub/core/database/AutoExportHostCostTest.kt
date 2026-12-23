package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random

/** Opt-in Linux/Robolectric measurement of the actual snapshot, validation and kage components. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AutoExportHostCostTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val cpu = ManagementFactory.getThreadMXBean()

    @Test
    fun measureActualPersonalHubSnapshotAndProtectionOnHost() {
        val path = System.getenv("PH_HOST_EXPORT_COST")
        assumeTrue("Set PH_HOST_EXPORT_COST to a new absolute evidence file", !path.isNullOrBlank())
        val result = File(checkNotNull(path))
        require(result.isAbsolute && result.createNewFile())
        val reps = System.getenv("PH_HOST_EXPORT_REPETITIONS")?.toInt() ?: 5
        require(reps in 1..30)
        require(cpu.isCurrentThreadCpuTimeSupported)
        val live = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        check(!live.exists()) { "Expected a new Robolectric sandbox" }
        val snapshot = File(context.cacheDir, "qa-export-actual.db")
        val key = MlKem768X25519Identity(ByteArray(32) { (it + 1).toByte() })
        try {
            val database = PersonalHubDatabase.get(context).openHelper.writableDatabase
            var photoCount = 0
            result.bufferedWriter().use { output ->
                output.appendLine("target_mb,repetition,phase,wall_ms,thread_cpu_ms,input_bytes,output_bytes")
                for (tier in listOf(50, 150, 500)) {
                    photoCount = seed(database, tier, photoCount)
                    repeat(reps) { index ->
                        val rep = index + 1
                        val generation = measure(output, tier, rep, "snapshot", { live.length() to snapshot.length() }) {
                            DatabaseVault.snapshot(context, snapshot)
                        }
                        val sourceHash = DatabaseVault.fileHash(snapshot)
                        val protected = measure(output, tier, rep, "encrypt", { size -> snapshot.length() to size.file.length() }) {
                            snapshot.inputStream().use {
                                BackupFileProtection.prepare(context, it, BackupProtectionMode.ENCRYPTED, key.recipient().encodeToString())
                            }
                        }
                        protected.use { encrypted ->
                            val restored = measure(output, tier, rep, "decrypt", { stage -> encrypted.file.length() to stage.file.length() }) {
                                encrypted.file.inputStream().use {
                                    BackupFileProtection.decrypt(context, it, key.encodeToString(), snapshot.length())
                                }
                            }
                            restored.use { decoded ->
                                measure(output, tier, rep, "verify_sqlite", { decoded.file.length() to 0L }) {
                                    check(DatabaseVault.fileHash(decoded.file) == sourceHash)
                                    check(DatabaseVault.validate(context, decoded.file) == generation)
                                }
                                if (tier == 500 && rep == reps) {
                                    // The existing Robolectric restore tests shim only directory fsync.
                                    DatabaseVault.setDirectorySyncForTests { }
                                    try {
                                        measure(output, tier, rep, "import", { decoded.file.length() to live.length() }) {
                                            DatabaseVault.importDatabaseFile(context, decoded.file)
                                            // Production restarts after import. Reopen the gate in this sandbox.
                                            DatabaseGate.resume()
                                            check(DatabaseVault.currentGeneration(context) == generation)
                                        }
                                    } finally {
                                        DatabaseVault.setDirectorySyncForTests(null)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
            Files.deleteIfExists(snapshot.toPath())
        }
    }

    private fun seed(db: SupportSQLiteDatabase, tier: Int, previous: Int): Int {
        var count = previous
        val random = Random(71000L + tier)
        val photo = ByteArray(512 * 1024)
        val digest = MessageDigest.getInstance("SHA-256")
        fun bytes() = db.query("PRAGMA page_count").use {
            check(it.moveToFirst())
            it.getLong(0) * db.pageSize
        }
        while (bytes() < tier * 1_000_000L) {
            db.beginTransactionNonExclusive()
            try {
                repeat(4) {
                    val id = -10000L - count++
                    random.nextBytes(photo)
                    val hash = digest.digest(photo).joinToString("") { "%02x".format(it) }
                    db.execSQL("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(?,?,1,1)",
                        arrayOf<Any>(id, "synthetic-ph-$id"))
                    db.execSQL("INSERT INTO contact_fields(id,contact_id,field_type,value,added_at,position,is_primary) VALUES(?,?,'photo','synthetic',1,0,0)",
                        arrayOf<Any>(id, id))
                    db.execSQL("INSERT INTO people_photos(field_id,contact_id,reference,mime_type,bytes,sha256,created_at) VALUES(?,?,'synthetic','image/jpeg',?,?,1)",
                        arrayOf<Any>(id, id, photo, hash))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return count
    }

    private fun <T> measure(
        output: java.io.BufferedWriter,
        tier: Int,
        repetition: Int,
        phase: String,
        bytes: (T) -> Pair<Long, Long>,
        operation: () -> T,
    ): T {
        val started = System.nanoTime()
        val cpuStarted = cpu.currentThreadCpuTime
        val value = operation()
        val cpuMs = (cpu.currentThreadCpuTime - cpuStarted) / 1e6
        val wallMs = (System.nanoTime() - started) / 1e6
        val (read, written) = bytes(value)
        output.appendLine("$tier,$repetition,$phase,$wallMs,$cpuMs,$read,$written")
        output.flush()
        return value
    }
}
