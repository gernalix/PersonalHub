package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.os.Trace
import android.provider.DocumentsContract
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import kage.crypto.mlkem.MlKem768X25519Identity
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Follows AutoExportRuntimeCostQaTest's photo/WAL fixture, in the standalone database test APK. */
class AutoExportCostDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val clock get() = SystemClock.elapsedRealtimeNanos()
    private val keys = MlKem768X25519Identity(ByteArray(32) { (it + 1).toByte() })
    private val root get() = File(context.cacheDir, "backup-provider-fixture")
    private val dbFile get() = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
    private var nextId = 0L
    private var photos = 0

    @Test
    fun measureSnapshotProtectionSafAndConcurrentWrites() {
        check(context.packageName == "com.gernalix.personalhub.core.database.test.qa71")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT == 35)
        check(args.getString("autoExportCostAuthorized") == "true")
        check(!dbFile.exists() && !root.exists()) { "Use a fresh dedicated test package" }

        val sizes = ints("sizes", "50,150,500")
        val loads = args.getString("loads", "light,moderate,intensive").split(",")
        val repeats = ints("repetitions", "3").single().also { require(it in 1..30) }
        val mode = args.getString("mode", "cost")
        require(mode in setOf("cost", "live", "timed"))
        require(mode != "live" || sizes.size == 1) { "Run the import check with one database size" }
        val folder = DocumentsContract.buildTreeDocumentUri("${context.packageName}.backupdocuments", "root")
        val publisher = DatabaseVault.completeBackupPublisher(context, folder)
        val work = File(context.cacheDir, "auto-export-cost")
        check(work.mkdirs())
        try {
            DatabaseGate.resume()
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            row("environment", "api" to Build.VERSION.SDK_INT, "fingerprint" to Build.FINGERPRINT,
                "sqlite" to db.query("SELECT sqlite_version()").use { it.moveToFirst(); it.getString(0) },
                "page_bytes" to db.pageSize, "provider" to folder.authority)
            for (size in sizes.sorted()) {
                require(size in 1..500)
                seed(db, size)
                row("fixture", "target_mb" to size, "bytes" to dbFile.length(), "photos" to photos)
                if (mode == "live") {
                    live(db, publisher, work, size)
                } else if (mode == "timed") {
                    timed(db, publisher, work, size)
                } else {
                    repeat(repeats) { repeat ->
                        for (load in loads.shuffled(kotlin.random.Random(7100 + size + repeat))) {
                            val arms = listOf("baseline", "plain", "age")
                                .shuffled(kotlin.random.Random(7200 + size + repeat + load.hashCode()))
                            for (arm in arms) cost(db, publisher, work, size, load, arm, repeat + 1)
                        }
                    }
                }
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
            root.deleteRecursively()
            work.deleteRecursively()
        }
    }

    private fun ints(name: String, default: String) = args.getString(name, default).split(",").map(String::toInt)

    private fun seed(db: SupportSQLiteDatabase, size: Int) {
        // Seed independent synthetic photo bytes and a valid digest per row.
        val rng = Random(71000L + size)
        val photo = ByteArray(512 * 1024)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun pageBytes(sql: String) = db.query(sql).use { it.moveToFirst(); it.getLong(0) }
        while (pageBytes("PRAGMA page_count") * db.pageSize < size * 1_000_000L) {
            db.beginTransactionNonExclusive()
            try {
                repeat(4) {
                    val id = -10000L - photos++
                    rng.nextBytes(photo)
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
        db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { check(it.moveToFirst() && it.getInt(0) == 0) }
    }

    private data class Commit(val id: Long, val start: Long, val done: Long)

    private fun mutate(db: SupportSQLiteDatabase): Commit {
        val start = clock
        // Both workloads have one writer. Inserts are retained, so absence in the
        // exported prefix cannot be confused with a later edit overwriting a value.
        val id = ++nextId
        db.beginTransactionNonExclusive()
        try {
            val t = 1_700_000_000_000L + id
            when ((id % 3).toInt()) {
                0 -> db.execSQL("UPDATE contacts SET updated_at=? WHERE id=-10000", arrayOf<Any>(t))
                1 -> db.execSQL("INSERT INTO sessions(id,title,start_ms,end_ms,created_at_ms,updated_at_ms) VALUES(?, 'Synthetic Timer',?,?,?,?)",
                    arrayOf<Any>(id, t - 60_000, t, t, t))
                2 -> db.execSQL("UPDATE contact_fields SET description=?,edited_at=? WHERE id=-10000",
                    arrayOf<Any>("Synthetic people edit $id", t))
            }
            db.execSQL("INSERT INTO quick_event_entries(id,title,timestamp_ms,created_at_ms,updated_at_ms) VALUES(?,'Synthetic Quick Event',?,?,?)",
                arrayOf<Any>(id, t, t, t))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return Commit(id, start, clock)
    }

    private fun cost(
        db: SupportSQLiteDatabase,
        publisher: DatabaseVault.ExportPublisher,
        work: File,
        size: Int,
        load: String,
        arm: String,
        repetition: Int,
        keepCanonical: Boolean = false,
    ): Export? {
        val gap = when (load) {
            "light" -> 1000L
            "moderate" -> 250L
            "intensive" -> 50L
            else -> error("Unknown load $load")
        }
        val prefix = "$size/$load/$arm/$repetition"
        val running = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val writer = executor.submit<List<Commit>> {
            buildList {
                add(mutate(db))
                started.countDown()
                while (running.get() && size < 4096) {
                    SystemClock.sleep(gap)
                    if (running.get()) add(mutate(db))
                }
            }
        }
        try {
            check(started.await(20, TimeUnit.SECONDS))
            val begin = clock
            val result = if (arm == "baseline") {
                val window = args.getString("baselineMs", "5000").toLong()
                memory { SystemClock.sleep(window) }.also {
                    row("baseline", "sample" to prefix, "wall_ms" to window,
                        "mean_rss_kib" to it.mean, "peak_rss_kib" to it.peak, "rss_samples" to it.count)
                }
                null
            } else {
                export(publisher, work, arm == "age", prefix)
            }
            val end = clock
            running.set(false)
            val commits = writer.get(30, TimeUnit.SECONDS)
            emitCommits(prefix, commits, begin, end, result)
            return result
        } finally {
            running.set(false)
            executor.shutdown()
            check(executor.awaitTermination(35, TimeUnit.SECONDS))
            if (!keepCanonical) publisher.list().forEach { check(it.delete()) }
        }
    }

    private data class Export(val snapshotEnd: Long, val published: Long, val lastId: Long)
    private data class Rss(val mean: Double?, val peak: Long?, val count: Int)

    private fun memory(block: () -> Unit): Rss {
        val pending = AtomicBoolean(true)
        val samples = mutableListOf<Long>()
        val sample = {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmRSS:") }?.split(Regex("\\s+"))?.get(1)?.toLongOrNull()
            }?.let(samples::add)
        }
        val observer = thread(name = "ph-qa-rss") {
            do {
                sample()
                SystemClock.sleep(100)
            } while (pending.get())
            sample()
        }
        try {
            block()
        } finally {
            pending.set(false)
            observer.join()
        }
        return Rss(samples.takeIf { it.isNotEmpty() }?.average(), samples.maxOrNull(), samples.size)
    }

    private fun io() = runCatching {
        File("/proc/thread-self/io").readLines().associate { line ->
            line.substringBefore(':') to line.substringAfter(':').trim().toLong()
        }
    }.getOrDefault(emptyMap())

    private fun <T> phase(sample: String, name: String, block: () -> T): T {
        val before = io()
        Trace.beginSection("PH.exportCost.$name")
        val start = clock
        val cpu = Debug.threadCpuTimeNanos()
        return try {
            block()
        } finally {
            val cpuMs = (Debug.threadCpuTimeNanos() - cpu) / 1e6
            val ms = (clock - start) / 1e6
            Trace.endSection()
            val after = io()
            row("phase", "sample" to sample, "phase" to name, "wall_ms" to ms,
                "cpu_ms" to cpuMs.takeIf { cpu >= 0 }, "rchar" to delta(before, after, "rchar"),
                "wchar" to delta(before, after, "wchar"), "read_bytes" to delta(before, after, "read_bytes"),
                "write_bytes" to delta(before, after, "write_bytes"))
        }
    }

    private fun delta(before: Map<String, Long>, after: Map<String, Long>, key: String) =
        before[key]?.let { initial -> after[key]?.minus(initial) }

    private fun export(
        publisher: DatabaseVault.ExportPublisher,
        work: File,
        encrypted: Boolean,
        sample: String,
        importCopy: Boolean = false,
    ): Export {
        val snapshot = File(work, "snapshot.db")
        val verify = File(work, "readback.db")
        val begin = clock
        var snapshotEnd = 0L
        var published = 0L
        var lastId = 0L
        var cipherBytes = 0L
        var plainBytes = 0L
        val name = if (encrypted) "personalhub.db.age" else "personalhub.db"
        val stageName = "$name.tmp"
        val oldName = "$name.old.tmp"
        val rss = memory {
            try {
                val generation = phase(sample, "snapshot") { DatabaseVault.snapshot(context, snapshot) }
                snapshotEnd = clock
                plainBytes = snapshot.length()
                val protected = if (encrypted) phase(sample, "encrypt") {
                    snapshot.inputStream().use {
                        BackupFileProtection.prepare(context, it, BackupProtectionMode.ENCRYPTED, keys.recipient().encodeToString())
                    }
                } else null
                protected.use {
                    val source = protected?.file ?: snapshot
                    cipherBytes = source.length()
                    val expected = phase(sample, "hash_source") { DatabaseVault.fileHash(source) }
                    val previous = publisher.find(name)
                    val stage = phase(sample, "saf_write") {
                        publisher.create(stageName).also { publisher.writeFrom(source, it) }
                    }
                    val stagedHash = phase(sample, "verify_staged") { publisher.openRead(stage).use(::sha256) }
                    check(stagedHash == expected)
                    val canonical = phase(sample, "saf_rename") {
                        previous?.let { publisher.rename(it, oldName) }
                        publisher.rename(stage, name)
                    }
                    try {
                        phase(sample, "verify_canonical_bytes") { publisher.readTo(canonical, verify) }
                        val hash = phase(sample, "verify_canonical_hash") { DatabaseVault.fileHash(verify) }
                        check(hash == expected)
                        val decoded = if (encrypted) phase(sample, "verify_decrypt") {
                            verify.inputStream().use {
                                BackupFileProtection.decrypt(context, it, keys.encodeToString(), plainBytes)
                            }
                        } else null
                        decoded.use {
                            val restored = decoded?.file ?: verify
                            lastId = phase(sample, "verify_sqlite") {
                                check(DatabaseVault.validate(context, restored) == generation)
                                committedPrefix(restored)
                            }
                            if (importCopy) {
                                phase(sample, "qa_import") {
                                    DatabaseVault.importDatabaseFile(context, restored)
                                    check(committedPrefix(dbFile) == lastId)
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        check(canonical.delete())
                        publisher.find(oldName)?.let { publisher.rename(it, name) }
                        throw error
                    }
                    phase(sample, "saf_retire") {
                        publisher.find(oldName)?.let { check(it.delete()) }
                        check(publisher.list().map { it.name } == listOf(name))
                    }
                    published = clock
                }
            } finally {
                snapshot.delete()
                verify.delete()
            }
        }
        row("export", "sample" to sample, "wall_ms" to (published - begin) / 1e6,
            "begin_ns" to begin, "snapshot_end_ns" to snapshotEnd, "published_ns" to published,
            "sqlite_bytes" to plainBytes, "published_bytes" to cipherBytes, "last_commit" to lastId,
            "mean_rss_kib" to rss.mean, "peak_rss_kib" to rss.peak, "rss_samples" to rss.count,
            "validated" to true)
        return Export(snapshotEnd, published, lastId)
    }

    private fun committedPrefix(file: File): Long =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*), coalesce(max(id),0) FROM quick_event_entries WHERE id>0", null).use {
                check(it.moveToFirst() && it.getLong(0) == it.getLong(1)) { "Export has a missing commit" }
                it.getLong(1)
            }
        }

    private fun sha256(input: java.io.InputStream): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val block = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(block)
            if (count < 0) break
            digest.update(block, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun emitCommits(sample: String, commits: List<Commit>, begin: Long, end: Long, export: Export?) {
        for (commit in commits) {
            val visible = export?.takeIf { commit.id <= it.lastId }?.published
            row("commit", "sample" to sample, "id" to commit.id, "started_ns" to commit.start,
                "committed_ns" to commit.done, "db_ms" to (commit.done - commit.start) / 1e6,
                "during_export" to (export != null && commit.start in begin..end),
                "during_snapshot" to (export != null && commit.start in begin..export.snapshotEnd),
                "visible_ns" to visible)
        }
    }

    private fun live(db: SupportSQLiteDatabase, publisher: DatabaseVault.ExportPublisher, work: File, size: Int) {
        val first = checkNotNull(cost(db, publisher, work, size, "intensive", "age", 1, keepCanonical = true))
        val last = mutate(db)
        val result = export(publisher, work, true, "$size/live/catchup/2", importCopy = true)
        check(result.lastId == last.id && result.lastId > first.lastId)
        emitCommits("$size/live/catchup/2", listOf(last), last.done, result.published, result)
        row("import", "target_mb" to size, "last_commit" to last.id, "verified" to true)
        publisher.list().forEach { check(it.delete()) }
    }

    private fun timed(db: SupportSQLiteDatabase, publisher: DatabaseVault.ExportPublisher, work: File, size: Int) {
        val offsets = requireNotNull(args.getString("commitScheduleMs")).split(",").map(String::toLong)
        require(offsets.isNotEmpty() && offsets.first() >= 0 && offsets.zipWithNext().all { (a, b) -> a <= b })
        val quietMs = args.getString("quietMs", "30000").toLong()
        val capMs = args.getString("capMs", "0").toLong()
        val arm = args.getString("timedArm", "age")
        require(arm in setOf("plain", "age", "baseline") && quietMs in 0..120000 && capMs in 0..120000)
        val label = "$size/timed/$arm-$quietMs-$capMs"
        val queue = LinkedBlockingQueue<Commit>()
        val start = clock
        val executor = Executors.newSingleThreadExecutor()
        val writer = executor.submit<List<Commit>> {
            offsets.map { offset ->
                val due = start + TimeUnit.MILLISECONDS.toNanos(offset)
                while (clock < due) SystemClock.sleep(1 + TimeUnit.NANOSECONDS.toMillis(due - clock).coerceAtLeast(0))
                mutate(db).also(queue::add)
            }
        }
        try {
            val exports = mutableListOf<Export>()
            val pending = ArrayDeque<Commit>()
            var consumed = 0
            while (consumed < offsets.size || pending.isNotEmpty()) {
                if (pending.isEmpty()) {
                    pending.add(checkNotNull(queue.poll(3, TimeUnit.MINUTES)) { "No confirmed commit" })
                    consumed++
                }
                if (arm == "baseline") {
                    pending.clear()
                    continue
                }
                if (quietMs > 0) {
                    val cap = if (capMs == 0L) Long.MAX_VALUE else
                        pending.first().done + TimeUnit.MILLISECONDS.toNanos(capMs)
                    while (consumed < offsets.size) {
                        val deadline = minOf(cap, pending.last().done + TimeUnit.MILLISECONDS.toNanos(quietMs))
                        val more = queue.poll((deadline - clock).coerceAtLeast(0), TimeUnit.NANOSECONDS) ?: break
                        pending.add(more)
                        consumed++
                        if (clock >= cap) break
                    }
                    val deadline = minOf(cap, pending.last().done + TimeUnit.MILLISECONDS.toNanos(quietMs))
                    val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - clock)
                    if (remaining > 0) SystemClock.sleep(remaining)
                }
                val result = export(publisher, work, arm == "age", "$label/${exports.size + 1}")
                exports.add(result)
                if (quietMs == 0L) {
                    pending.removeFirst()
                } else {
                    val arrived = mutableListOf<Commit>()
                    consumed += queue.drainTo(arrived)
                    pending.addAll(arrived)
                    while (pending.firstOrNull()?.let { it.id <= result.lastId } == true) pending.removeFirst()
                }
            }
            val commits = writer.get(30, TimeUnit.SECONDS)
            for (commit in commits) {
                val visible = exports.firstOrNull { it.lastId >= commit.id }?.published
                row("commit", "sample" to label, "id" to commit.id, "started_ns" to commit.start,
                    "committed_ns" to commit.done, "db_ms" to (commit.done - commit.start) / 1e6,
                    "visible_ns" to visible)
            }
            check(arm == "baseline" || exports.last().lastId == commits.last().id)
        } finally {
            executor.shutdownNow()
            check(executor.awaitTermination(30, TimeUnit.SECONDS))
            publisher.list().forEach { check(it.delete()) }
        }
    }

    private fun row(kind: String, vararg fields: Pair<String, Any?>) {
        val line = JSONObject().put("kind", kind).put("run_id", args.getString("runId", "manual"))
        for ((key, value) in fields) line.put(key, value ?: JSONObject.NULL)
        Log.i("PHExportCost", line.toString())
    }
}
