package com.gernalix.common.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * One owner per application process. An atomic index exposes a verified set of independent
 * profile files. Restore and deletion retain the old set until another destructive operation.
 */
class ProfileStore(
    context: Context,
    schema: ProductSchema,
    private val onCommit: () -> Unit,
) {
    companion object { const val MAX_PROFILES = 128 }
    private val resources = context.resources
    private val root = File(context.noBackupFilesDir, "local-data")
    private val index = AtomicFile(File(root, "index.json"))
    private val creating = AtomicFile(File(root, "first-profile.json"))
    private val db = ProfileDatabase(context.packageName, schema, root)
    private var loaded: Catalog? = null
    private var inUse = false

    private data class Slot(
        val profile: Profile,
        val token: String = UUID.randomUUID().toString(),
        val scope: String = UUID.randomUUID().toString(),
    ) {
        init { require(Profile.isId(token) && Profile.isId(scope)) }
    }

    private data class Layout(val active: String, val slots: List<Slot>, val version: String = UUID.randomUUID().toString()) {
        init {
            require(Profile.isId(version))
            slots.map { it.profile }.requireValid(active)
            require(slots.distinctBy { it.token }.size == slots.size)
            require(slots.distinctBy { it.scope }.size == slots.size)
        }
        fun get(id: String) = slots.single { it.profile.id == id }
        fun json() = JSONObject().put("active", active).put("version", version).put("slots",
            JSONArray().apply { slots.forEach { slot ->
                put(JSONObject().put("profile", slot.profile.id).put("name", slot.profile.name).put("file", slot.token)
                    .put("scope", slot.scope))
            } })
    }

    private data class Catalog(val now: Layout, val previous: Layout? = null)
    private fun file(slot: Slot) = File(root, slot.token + ".sqlite")

    private fun parse(json: JSONObject): Layout {
        val array = json.getJSONArray("slots")
        require(array.length() in 1..MAX_PROFILES)
        return Layout(json.getString("active"), List(array.length()) { i ->
            val item = array.getJSONObject(i)
            Slot(Profile(item.getString("profile"), item.getString("name")), item.getString("file"),
                item.optString("scope", item.getString("file")))
        }, json.getString("version"))
    }

    private fun load(): Catalog {
        val data = JSONObject(index.readFully().toString(Charsets.UTF_8))
        require(data.getInt("format") == 1)
        return Catalog(parse(data.getJSONObject("now")), data.optJSONObject("previous")?.let(::parse))
    }

    private fun write(target: AtomicFile, value: JSONObject) {
        val content = value.toString().toByteArray()
        val stream = target.startWrite()
        try {
            stream.write(content)
            stream.fd.sync()
            target.finishWrite(stream)
        } catch (error: Throwable) {
            target.failWrite(stream)
            throw error
        }
        check(target.readFully().contentEquals(content))
    }

    private fun persist(value: Catalog) {
        val json = JSONObject().put("format", 1).put("now", value.now.json()).put("previous", value.previous?.json())
        try { write(index, json) } finally { loaded = null }
        check(load() == value)
        loaded = value
    }

    private fun AtomicFile.present() = baseFile.exists() || File(baseFile.path + ".bak").exists()

    /** The first launch can be interrupted between creating a database and publishing its catalog.
     * Only the recorded empty bootstrap candidate may be adopted, never an arbitrary existing file. */
    private fun initialize() {
        val existing = checkNotNull(root.listFiles()).filter { it.extension == "sqlite" }
        val layout = if (creating.present()) {
            parse(JSONObject(creating.readFully().toString(Charsets.UTF_8)))
        } else {
            check(existing.isEmpty())
            val slot = Slot(Profile.create(resources.getString(R.string.profile_default_name)))
            Layout(slot.profile.id, listOf(slot)).also { write(creating, it.json()) }
        }
        val slot = layout.slots.single()
        val target = file(slot)
        check(existing.all { it == target })
        if (!target.exists()) {
            val stage = File(root, "first-profile.pending")
            if (stage.exists()) check(SQLiteDatabase.deleteDatabase(stage))
            db.initialize(stage, slot.profile)
            check(stage.renameTo(target))
        }
        check(db.inspect(target) == SnapshotInfo(slot.profile, 0))
        persist(Catalog(layout))
    }

    private fun cleanup(value: Catalog) {
        val live = (value.now.slots + value.previous?.slots.orEmpty()).map { file(it).name }.toSet()
        root.listFiles().orEmpty().filter {
            it.isFile && it.extension == "sqlite" && Profile.isId(it.nameWithoutExtension) && it.name !in live
        }.forEach { runCatching { SQLiteDatabase.deleteDatabase(it) } }
    }

    private fun current(): Catalog {
        check(!inUse) { "Nested storage operations are not allowed" }
        loaded?.let { return it }
        check(root.isDirectory || root.mkdirs())
        if (!index.present()) initialize()
        val value = load()
        if (creating.present()) creating.delete()
        value.now.slots.forEach { check(db.inspectManaged(file(it)).profile == it.profile) }
        loaded = value
        cleanup(value)
        return value
    }

    private fun publish(layout: Layout, destructive: Boolean = false) {
        val old = current()
        val value = Catalog(layout, if (destructive) old.now else old.previous)
        persist(value)
        cleanup(value)
        notifyCommit()
    }

    private fun notifyCommit() {
        // A scheduling failure cannot turn a committed change into a failed write.
        try { onCommit() } catch (_: Exception) { /* Startup and periodic recovery compare revisions. */ }
    }

    @Synchronized fun profiles(): ProfileList = current().let {
        ProfileList(it.now.get(it.now.active).profile, it.now.slots.map { slot -> slot.profile }, it.previous != null)
    }

    /** Device-only consent boundary. A clone, imported file or replacement always receives a fresh scope. */
    @Synchronized fun serviceScope(): String = current().now.let { it.get(it.active).scope }

    @Synchronized fun revision(): String {
        val layout = current().now
        val slot = layout.get(layout.active)
        return layout.version + ":" + db.generation(file(slot), slot.profile)
    }

    @Synchronized fun create(name: String, cloneActive: Boolean = false): Profile {
        val old = current().now
        val next = Slot(Profile.create(name))
        val layout = Layout(old.active, old.slots + next)
        if (cloneActive) {
            val source = old.get(old.active)
            check(db.duplicate(file(source), file(next)).profile == source.profile)
            db.write(file(next), source.profile, resources.getString(R.string.event_copy), next.profile) {}
        } else db.initialize(file(next), next.profile)
        publish(layout)
        return next.profile
    }

    @Synchronized fun rename(id: String, name: String) {
        val old = current().now
        val before = old.get(id)
        val after = Slot(Profile(id, name.trim()), scope = before.scope)
        if (before.profile == after.profile) return
        val layout = Layout(old.active, old.slots.map { if (it == before) after else it })
        db.duplicate(file(before), file(after))
        db.write(file(after), before.profile, resources.getString(R.string.event_rename), after.profile) {}
        publish(layout)
    }

    @Synchronized fun switchTo(id: String) {
        val old = current().now
        if (old.active == id) return
        val target = old.get(id)
        check(db.inspect(file(target)).profile == target.profile)
        publish(Layout(id, old.slots))
    }

    @Synchronized fun removeInactive(id: String) {
        val old = current().now
        require(id != old.active)
        publish(Layout(old.active, old.slots - old.get(id)), destructive = true)
    }

    /** Restore the entire previous layout, retaining the current layout so the operation is reversible. */
    @Synchronized fun undoReplacement() {
        val previous = requireNotNull(current().previous)
        previous.slots.forEach { check(db.inspectManaged(file(it)).profile == it.profile) }
        publish(Layout(previous.active, previous.slots), destructive = true)
    }

    private inline fun <T> exclusive(block: (Slot) -> T): T {
        val layout = current().now
        inUse = true
        return try { block(layout.get(layout.active)) } finally { inUse = false }
    }

    @Synchronized fun <T> read(profileId: String, block: SQLiteDatabase.() -> T): T = exclusive { slot ->
        require(slot.profile.id == profileId)
        db.read(file(slot), slot.profile, block)
    }

    @Synchronized fun <T> change(
        profileId: String, description: String, expectedRevision: String? = null, block: SQLiteDatabase.() -> T,
    ): T {
        if (expectedRevision != null) require(expectedRevision == revision())
        val result = exclusive { slot ->
            require(slot.profile.id == profileId)
            db.write(file(slot), slot.profile, description, block = block)
        }
        notifyCommit()
        return result
    }

    @Synchronized fun history(
        profileId: String, before: HistoryEvent? = null, limit: Int = 50, query: String = "",
    ): List<HistoryEvent> = read(profileId) {
        require(limit in 1..100 && query.length <= 512)
        val filters = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        if (before != null) {
            filters += "(recorded_at_ms < ? OR (recorded_at_ms = ? AND id > ?))"
            arguments += listOf(before.timestampMs.toString(), before.timestampMs.toString(), before.id)
        }
        if (query.isNotBlank()) {
            // Search literally, including percent signs and underscores from user text.
            filters += "instr(lower(description),lower(?)) > 0"
            arguments += query.trim()
        }
        val where = if (filters.isEmpty()) "" else filters.joinToString(" AND ", " WHERE ")
        rawQuery("SELECT id, recorded_at_ms, description FROM local_history" + where +
            " ORDER BY recorded_at_ms DESC, id LIMIT " + limit, arguments.toTypedArray()).use { rows ->
            buildList { while (rows.moveToNext()) add(HistoryEvent(rows.getString(0), rows.getLong(1), rows.getString(2))) }
        }
    }

    @Synchronized fun capture(directory: File): Capture {
        val layout = current().now
        val revision = revision()
        val copies = layout.slots.map { slot ->
            val target = File(directory, slot.profile.id + ".sqlite")
            check(db.duplicate(file(slot), target).profile == slot.profile)
            target
        }
        return Capture(layout.active, revision, copies)
    }

    /** All imports consume detached, app-private files only. Every file passes schema and product checks. */
    @Synchronized fun inspectDetached(file: File): Profile = db.inspect(file).profile

    @Synchronized fun replaceAll(
        active: String, sources: List<File>, expectedActive: String, expectedRevision: String? = null,
    ) {
        require(current().now.active == expectedActive)
        if (expectedRevision != null) require(expectedRevision == revision())
        require(sources.size in 1..MAX_PROFILES)
        val slots = sources.map { source ->
            val slot = Slot(db.inspect(source).profile)
            check(db.duplicate(source, file(slot)).profile == slot.profile)
            slot
        }
        publish(Layout(active, slots), destructive = true)
    }

    @Synchronized fun importProfile(
        source: File, replaceActive: Boolean, expectedActive: String, expectedRevision: String? = null,
    ) {
        if (expectedRevision != null) require(expectedRevision == revision())
        val old = current().now
        require(old.active == expectedActive)
        val profile = db.inspect(source).profile
        val slot = Slot(profile)
        val layout = if (replaceActive) {
            require(profile.id == old.active)
            Layout(old.active, old.slots.map { if (it.profile.id == old.active) slot else it })
        } else Layout(old.active, old.slots + slot)
        check(db.duplicate(source, file(slot)).profile == profile)
        publish(layout, destructive = replaceActive)
    }

    private class NoHistoryChanges : RuntimeException()

    @Synchronized fun mergeHistory(source: File, expectedActive: String, expectedRevision: String? = null): Int {
        require(current().now.active == expectedActive)
        val original = db.inspect(source).profile
        check(original.id == expectedActive)
        return try {
            change(expectedActive, resources.getString(R.string.event_import), expectedRevision) {
                val target = this
                db.read(source, original) {
                    rawQuery("SELECT id, recorded_at_ms, description FROM local_history", null).use { rows ->
                        var count = 0
                        while (rows.moveToNext()) {
                            val id = rows.getString(0)
                            val at = rows.getLong(1)
                            val text = rows.getString(2)
                            require(Profile.isId(id) && text.length <= 512)
                            target.rawQuery("SELECT recorded_at_ms, description FROM local_history WHERE id=?", arrayOf(id)).use {
                                if (it.moveToFirst()) {
                                    require(it.getLong(0) == at && it.getString(1) == text)
                                } else {
                                    target.execSQL("INSERT INTO local_history VALUES (?,?,?)", arrayOf<Any>(id, at, text))
                                    count++
                                }
                            }
                        }
                        if (count == 0) throw NoHistoryChanges()
                        count
                    }
                }
            }
        } catch (_: NoHistoryChanges) {
            // A repeated import has no event of its own and must not schedule another export.
            0
        }
    }
}
