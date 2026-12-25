package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode

/** Accept the existing V2 registry in place. All subsequent checkpoints live in
 * the active PH database. Discovery after a clean reinstall uses real app links. */
internal class WorkflowySyncIndex(
    private val tree: ProjectionTree,
    private val scope: String,
    rootNodes: List<WorkflowyProjectionNode>,
    legacyRootMarker: String,
) {
    companion object {
        const val NAME = "PersonalHub · Sync metadata"
        private const val PAGE_SIZE = 32
        private val HASH = Regex("[0-9a-f]{64}")
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        private const val INVALID = "Invalid Workflowy sync metadata; manual reconciliation required"
    }

    /** A placement is a location of an origin, never an independent copy of its text.
     * A blank ID is a durable create intent. We can discover the result of a lost
     * response without ever adopting an unrelated user mirror. */
    data class Placement(
        val parent: String,
        val id: String = "",
        val calendar: Boolean = false,
        val owned: Boolean = true,
    ) {
        fun encode() = listOf(parent, id, if (calendar) "d" else "r", if (owned) "1" else "0").joinToString(":")
    }

    /** P = pending, S = synced, R = removed, C = container, A = nested display field.
     * Pending days include EVERY location where a mirror may exist after a
     * lost HTTP response; they are reduced only after successful reconciliation. */
    data class Record(
        val key: String, val id: String, val parent: String,
        val days: Set<String> = emptySet(), val digest: String = "", val state: String = "P",
        val titleHash: String = "", val previousTitle: String = "", val placements: List<Placement> = emptyList(),
    ) {
        // Preserve the six V2 fields and extend only the private, local encoding.
        fun encode(): String {
            val base = listOf(key, id, parent, days.sorted().joinToString("+"), digest, state).joinToString(",")
            return if (titleHash.isEmpty() && previousTitle.isEmpty() && placements.isEmpty() && state != "A") base
            else base + ",$titleHash,$previousTitle," + placements.sortedBy { it.parent }.joinToString("+") { it.encode() }
        }
    }

    private val byKey = linkedMapOf<String, Record>()
    private val byId = mutableMapOf<String, String>()
    private val buckets = "0123456789abcdef"
    private val dirty = mutableSetOf<Char>()
    private val store = tree.journal
    private val binding = syncHash(scope)
    private val prefix = "PH_SYNC_INDEX_V2|$binding|"
    private val header = "3|$binding|"
    private var recovery = false
    val recovering get() = recovery

    init {
        val anchor = rootNodes.filter { it.mirrorOrigin == null &&
            (it.note == prefix + "index" || it.note.startsWith(prefix + "index|")) }
        check(anchor.size <= 1) { INVALID }
        val roots = rootNodes.filter { it.mirrorOrigin == null && it.note.contains(homeLink(scope)) }
        check(roots.size <= 1) { INVALID }
        val local = store.read("header")
        if (local != null) {
            check(local == header + "ready" || local == header + "rebuild") { INVALID }
            recovery = local.endsWith("rebuild")
            for (bucket in buckets) {
                val value = checkNotNull(store.read(bucket.toString())) { INVALID }
                val payload = value.substringAfter('|', "")
                check(value == checksum(bucket, payload)) { INVALID }
                decode(payload, bucket, legacy = false)
            }
        } else {
            if (anchor.isNotEmpty()) loadLegacy(anchor.single(), roots.singleOrNull()?.id)
            if (roots.isNotEmpty()) {
                recovery = true
                val id = roots.single().id
                val previous = get(syncHash("root"))
                check(previous == null || previous.id == id) { INVALID }
                put(Record(syncHash("root"), id, "None", state = "C"), durable = false)
            }
            dirty.addAll(buckets.toList())
        }
        val root = get(syncHash("root"))
        if (root != null) {
            check(root.state == "C" && root.parent == "None" &&
                rootNodes.any { it.id == root.id && it.mirrorOrigin == null } &&
                (roots.isEmpty() || roots.single().id == root.id)) { INVALID }
        } else if (rootNodes.none { it.mirrorOrigin == null && it.note.startsWith(legacyRootMarker) }) {
            val other = rootNodes.mapNotNull { n ->
                if (n.mirrorOrigin != null || n.note.startsWith(prefix)) null
                else Regex("""^PH_SYNC_INDEX_V2\|[0-9a-f]{64}\|index\|([^|]+)\|""")
                    .find(n.note)?.groupValues?.get(1)?.takeIf(UUID::matches)
            }.toSet()
            check(rootNodes.none {
                it.mirrorOrigin == null && it.name in setOf("PersonalHub", "PersonalHub #ph") &&
                    it.id !in other && !it.note.startsWith("PH_SYNC_V1|") && !hasHomeLink(it.note)
            }) { INVALID }
        }
        if (local == null) {
            flush()
            store.write("header", header + if (recovery) "rebuild" else "ready")
        }
    }

    private fun loadLegacy(anchor: WorkflowyProjectionNode, homeId: String?) {
        val fields = anchor.note.removePrefix(prefix + "index").removePrefix("|").split('|')
        check(fields.size == 2 || fields.singleOrNull() == "") { INVALID }
        val registeredRoot = fields.first().takeIf(String::isNotEmpty)
        val manifest = fields.getOrNull(1).orEmpty().split(',').filter(String::isNotEmpty).toSet()
        check((registeredRoot == null || UUID.matches(registeredRoot)) && manifest.all(UUID::matches)) { INVALID }
        val direct = tree.children(anchor.id)
        val missing = manifest - direct.map { it.id }.toSet()
        // A completed V2 registry can keep its final page under the preceding
        // page. This blocks an older writer during an in-place transfer. Read
        // only that one declared location, never search the user's outline.
        val pages = if (missing.isEmpty()) direct else {
            check(anchor.completed && anchor.name == NAME && registeredRoot != null && homeId == registeredRoot &&
                fields.last() == manifest.sorted().joinToString(",") && missing.size == 1 &&
                direct.isNotEmpty() && direct.size + 1 == manifest.size &&
                direct.all { it.id in manifest && it.mirrorOrigin == null && it.note.startsWith(prefix + "page|") }) { INVALID }
            val last = checkNotNull(tree.children(direct.last().id).singleOrNull()) { INVALID }
            check(last.id == missing.single() && last.mirrorOrigin == null && last.note.startsWith(prefix + "page|") &&
                tree.children(last.id).isEmpty()) { INVALID }
            direct + last
        }
        val found = mutableSetOf<String>()
        val pageKeys = mutableSetOf<String>()
        for (page in pages) {
            if (page.mirrorOrigin != null) continue
            if (!page.note.startsWith(prefix + "page|")) {
                check(!page.name.startsWith("Index ")) { INVALID }
                continue
            }
            val parts = page.note.removePrefix(prefix + "page|").split('|', limit = 4)
            check(parts.size == 4 && parts[0].length == 1 && parts[0].single() in buckets &&
                parts[1].toIntOrNull()?.let { it >= 0 } == true && pageKeys.add(parts[0] + ":" + parts[1]) &&
                syncHash(parts[3]) == parts[2] && found.add(page.id)) { INVALID }
            if (missing.isNotEmpty()) {
                check(!page.completed && page.name == "Index ${parts[0]}-${parts[1].toInt() + 1}") { INVALID }
            }
            decode(parts[3], parts[0].single(), legacy = true)
        }
        check(found.containsAll(manifest)) { INVALID }
        if (registeredRoot != null) check(get(syncHash("root"))?.id == registeredRoot) { INVALID }
    }

    private fun decode(payload: String, bucket: Char, legacy: Boolean) {
        val lines = payload.split(';').filter(String::isNotEmpty)
        check(!legacy || lines.size <= PAGE_SIZE) { INVALID }
        for (line in lines) {
            val f = line.split(',')
            check(f.size == 6 || !legacy && f.size == 9) { INVALID }
            val copies = f.getOrNull(8).orEmpty().split('+').filter(String::isNotEmpty).map {
                val v = it.split(':')
                check(v.size == 4 && v[2] in setOf("d", "r") && v[3] in setOf("0", "1")) { INVALID }
                Placement(v[0], v[1], v[2] == "d", v[3] == "1")
            }
            val record = Record(f[0], f[1], f[2], f[3].split('+').filter(String::isNotEmpty).toSet(), f[4], f[5],
                f.getOrNull(6).orEmpty(), f.getOrNull(7).orEmpty(), copies)
            validate(record)
            check(record.key.first() == bucket && record.key !in byKey && record.id !in byId) { INVALID }
            byKey[record.key] = record
            byId[record.id] = record.key
        }
    }

    private fun validate(r: Record) {
        check(HASH.matches(r.key) && UUID.matches(r.id) &&
            (UUID.matches(r.parent) || DATE.matches(r.parent) || r.parent=="None") &&
            r.days.all(DATE::matches) && (r.digest.isEmpty() || HASH.matches(r.digest)) &&
            listOf(r.titleHash, r.previousTitle).all { it.isEmpty() || HASH.matches(it) } &&
            r.placements.all { UUID.matches(it.parent) && (UUID.matches(it.id) || it.id.isEmpty() && it.owned && r.state=="P") } &&
            r.placements.map { it.parent }.distinct().size == r.placements.size &&
            (r.placements.isEmpty() || r.state in setOf("P","S")) &&
            r.state in setOf("C","P","S","R","A") &&
            (r.state!="C" || (r.days.isEmpty() && r.digest.isEmpty())) &&
            (r.state!="A" || (r.days.isEmpty() && r.titleHash.isNotEmpty())) &&
            (r.state!="S" || (r.days.size<=2 && r.digest.isNotEmpty())) &&
            (r.state!="R" || r.days.isEmpty())) { INVALID }
    }
    fun get(key: String) = byKey[key]
    fun forId(id: String): Record? = byId[id]?.let(::get)
    fun inParent(parent: String) = byKey.values.filter { it.parent == parent }
    fun records(): List<Record> = byKey.values.toList()
    val rootId get() = checkNotNull(get(syncHash("root"))).id

    fun put(record: Record, durable: Boolean = true) {
        validate(record)
        val old = byKey[record.key]
        check(old == null || old.id == record.id) { INVALID }
        check(byId[record.id] == null || byId[record.id] == record.key) { INVALID }
        val bucket = record.key.first()
        if (record != old) {
            byKey[record.key] = record
            byId[record.id] = record.key
            dirty.add(bucket)
        }
        if (durable) persist(bucket)
    }

    private fun checksum(bucket: Char, payload: String) = syncHash("$header$bucket|$payload") + "|" + payload

    private fun persist(bucket: Char) {
        if (bucket !in dirty) return
        val payload = byKey.values.filter { it.key.first() == bucket }.sortedBy { it.key }.joinToString(";") { it.encode() }
        store.write(bucket.toString(), checksum(bucket, payload))
        dirty.remove(bucket)
    }

    fun flush() = dirty.toList().forEach(::persist)

    fun finish() {
        flush()
        if (recovery) {
            store.write("header", header + "ready")
            recovery = false
        }
    }
}
