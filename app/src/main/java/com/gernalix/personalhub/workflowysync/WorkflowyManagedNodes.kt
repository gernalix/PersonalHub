package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import com.gernalix.personalhub.workflowysync.WorkflowySyncIndex.Record
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal interface ProjectionTree {
    val journal: WorkflowyJournal
    fun children(parent: String): List<WorkflowyProjectionNode>
    fun create(parent: String, name: String, note: String): WorkflowyProjectionNode
    fun update(id: String, name: String, note: String)
    fun mirror(origin: String, parent: String): String
    fun move(id: String, parent: String, position: Int)
    fun removeMirror(id: String)
    fun complete(id: String)
    fun dayId(day: String): String? = null
}

internal const val INVALID_INDEX = "Invalid Workflowy sync metadata; manual reconciliation required"
internal const val MANUAL_CHANGE = "Workflowy has a manual title or note change"
internal const val REMOVED = "Removed from PH"

// The editor localises the text of native dates when opening them. The date attributes are authoritative.
private val dateText = Regex("""(<time [^>]+>)[^<]*(</time>)""")
private val webAnchor = Regex("""(<a href="https?://[^"<>?#]+\?)([^"<>#]+)""")
private val querySeparator = Regex("""&(?=[A-Za-z0-9_.~-]+=)""")
// The editor may link a bare domain when the row is first opened. Only accept
// the same displayed host, with no path, parameters, user info or port.
private val autoDomain = Regex(""" · <a href="http://([a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z]{2,63})">\1</a>(?=$| #)""")
internal fun comparableTitle(title: String): String {
    val dates = dateText.replace(title) { it.groupValues[1] + it.groupValues[2] }
    if ("<a href=" !in dates) return dates
    val plain = autoDomain.replace(dates) { " · " + it.groupValues[1] }
    return webAnchor.replace(plain) { it.groupValues[1] + querySeparator.replace(it.groupValues[2], "&amp;") }
}
internal fun titleHash(title: String) = syncHash(comparableTitle(title))

// V2 included the English display label in its digest. Rebuild that exact spelling
// without relaxing the check on any date attribute, title text or note content.
private val legacyTime = Regex(
    """(<time startYear="(\d{4})" startMonth="(\d{1,2})" startDay="(\d{1,2})" startHour="(\d{1,2})" startMinute="(\d{1,2})">)[^<]*</time>"""
)
private val legacyLabel = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' HH:mm", Locale.ENGLISH)
private fun v2Text(text: String): String = legacyTime.replace(text) { match ->
    val parts = match.groupValues
    val time = runCatching { LocalDateTime.of(parts[2].toInt(), parts[3].toInt(), parts[4].toInt(),
        parts[5].toInt(), parts[6].toInt()) }.getOrNull()
    if (time == null) match.value else parts[1] + legacyLabel.format(time) + "</time>"
}

/** One reconciliation, one parent listing per visited location. Never traverse a mirror's children. */
internal class WorkflowyManagedNodes(val tree: ProjectionTree, private val scope: String, val inspect: Boolean) {
    private val cache = mutableMapOf<String, MutableList<WorkflowyProjectionNode>>()
    private val prefix = "PH_SYNC_V1|${syncHash(scope)}|"
    fun marker(hash: String) = "$prefix$hash|"
    fun children(id: String) = cache.getOrPut(id) { tree.children(id).toMutableList() }
    val index = WorkflowySyncIndex(tree, scope, children("None"), marker(syncHash("root")))
    private val creates = WorkflowyCreates(tree, index, ::children).also { it.resume() }
    private val recovered = hashSetOf<String>()
    private val previousOrders = tree.journal.read("order").orEmpty().split(',').toSet()
    private val orders = sortedSetOf<String>()
    private val archiveKey = "retired"
    private val existingArchive get() = index.get(syncHash(archiveKey))?.id
    // A restore can predate the final V2 moves. Only attach an archive under
    // this profile's root if it contains an original from the saved index.
    fun recoverArchive() {
        if (existingArchive != null || !index.recovering && !inspect) return
        val candidates = children(index.rootId).filter {
            it.completed && it.name == "Archive" && it.mirrorOrigin == null &&
                index.forId(it.id) == null && children(it.id).any { item ->
                    item.mirrorOrigin == null && index.forId(item.id) != null
                }
        }
        check(candidates.size <= 1) { MANUAL_CHANGE }
        val old = candidates.singleOrNull() ?: return
        index.put(Record(syncHash(archiveKey), old.id, index.rootId, state = "C"))
    }

    private fun archive(): String {
        val archive = ensure(index.rootId, archiveKey, "Archive")
        if (!archive.completed) {
            tree.complete(archive.id)
            val rows = children(index.rootId)
            rows[rows.indexOfFirst { it.id == archive.id }] = archive.copy(completed = true)
        }
        return archive.id
    }

    fun update(parent: String, node: WorkflowyProjectionNode, name: String, note: String): WorkflowyProjectionNode {
        if (node.note == note && (node.name == name || comparableTitle(node.name) == comparableTitle(name))) return node
        check(node.mirrorOrigin == null) { INVALID_INDEX }
        val siblings = children(parent)
        val position = siblings.indexOfFirst { it.id == node.id }
        check(position >= 0) { INVALID_INDEX }
        tree.update(node.id, name, note)
        return node.copy(name = name, note = note).also { siblings[position] = it }
    }

    fun move(node: WorkflowyProjectionNode, from: String, to: String, at: Int) {
        val source = children(from)
        val target = children(to)
        check(source.any { it.id == node.id } && (from == to || target.none { it.id == node.id })) { INVALID_INDEX }
        tree.move(node.id, to, at)
        source.removeAll { it.id == node.id }
        target.add(at.coerceAtMost(target.size), node)
    }

    // Only owned rows move. Leave user siblings in their existing relative order.
    fun order(parent: String, ids: List<String>) {
        if (ids.size < 2) return
        val signature = syncHash(parent + "|" + ids.joinToString(","))
        orders.add(signature)
        if (!inspect && parent !in cache && signature in previousOrders) return
        val siblings = children(parent)
        val managed = ids.toSet()
        check(managed.size == ids.size) { INVALID_INDEX }
        val slots = siblings.indices.filter { siblings[it].id in managed }
        check(slots.size == ids.size) { INVALID_INDEX }
        for ((i, id) in ids.withIndex()) {
            val pos = slots[i]
            if (siblings[pos].id != id) move(siblings.first { it.id == id }, parent, parent, pos)
        }
    }

    fun finish() {
        index.finish()
        val value = orders.joinToString(",")
        if (tree.journal.read("order") != value) tree.journal.write("order", value)
    }

    private fun find(parent: String, hash: String): WorkflowyProjectionNode? {
        val rows = children(parent)
        val matches = rows.filter { it.mirrorOrigin == null && it.note.startsWith(marker(hash)) }
        check(matches.size <= 1) { "Duplicate managed Workflowy nodes; manual reconciliation required" }
        val legacy = matches.singleOrNull()
        val known = index.get(hash) ?: return legacy
        val current = rows.singleOrNull { it.id == known.id && it.mirrorOrigin == null }
        check(legacy == null || known.id == legacy.id) { INVALID_INDEX }
        if (current != null) return current
        // Moving an obsolete row can succeed even when the response was lost.
        val from = existingArchive
        check(from != null && from != parent && known.state in setOf("A", "R", "P", "S")) { INVALID_INDEX }
        val retired = children(from).singleOrNull { it.id == known.id && it.mirrorOrigin == null }
        check(retired != null) { INVALID_INDEX }
        move(retired, from, parent, rows.size)
        return retired
    }

    fun ensure(parent: String, key: String, name: String): WorkflowyProjectionNode {
        val hash = syncHash(key)
        val mark = marker(hash) + "container"
        val link = when {
            key == "root" -> homeLink(scope)
            key.startsWith("calendar/") && key.count { it == '/' } == 1 -> homeLink(scope, key.substringAfter('/'))
            else -> ""
        }
        val node = find(parent, hash) ?: run {
            val matches = children(parent).filter {
                it.mirrorOrigin == null && index.forId(it.id) == null && when {
                    link.isNotBlank() -> it.note.contains(link)
                    key == archiveKey -> index.recovering && it.completed && it.name == name
                    else -> index.recovering && it.name == name
                }
            }
            check(matches.size <= 1) { MANUAL_CHANGE }
            matches.singleOrNull() ?: creates.create(parent, hash, "C", name, link)
        }
        val existing = index.get(hash)
        check(existing == null || existing.state == "C") { INVALID_INDEX }
        val record = Record(hash, node.id, parent, state = "C", titleHash = if (link.isNotEmpty()) titleHash(name) else "")
        if (existing != record) index.put(record)
        val title = if (node.name == "PersonalHub #ph" && name == "PersonalHub") name else node.name
        val old = if (node.note.startsWith(mark)) node.note.removePrefix(mark).trimStart('\n','\r') else node.note
        val note = if (link.isEmpty() || old.contains(link)) old else listOf(old, link).filter(String::isNotEmpty).joinToString("\n")
        return update(parent, node, title, note)
    }

    private fun adopt(parent: String, hash: String, node: WorkflowyProjectionNode): Record {
        val existing = index.get(hash)
        if (existing != null) {
            check(existing.id == node.id && existing.state in setOf("S", "P", "R")) { INVALID_INDEX }
            return existing
        }
        check(node.note.startsWith(marker(hash))) { INVALID_INDEX }
        val header = node.note.removePrefix(marker(hash)).substringBefore('\n').substringBefore('<')
        val removed = header.startsWith("removed")
        val previous = Regex("""(?:^|\|)day=(\d{4}-\d{2}-\d{2})""").find(header)?.groupValues?.get(1)
        return Record(hash, node.id, parent, if (removed) emptySet() else setOfNotNull(previous),
            state = if (removed) "R" else "P").also { index.put(it, durable = false) }
    }

    fun origin(parent: String, entry: SyncEntry, initial: String): WorkflowyProjectionNode {
        val hash = syncHash(entry.key)
        // A useful return link also covers loss of the local database between
        // the first POST and creation of the final nested shortcut.
        val node = find(parent, hash) ?: creates.create(parent, hash, "P", initial, appLink(scope, entry.ref))
        val record = adopt(parent, hash, node)
        if (record.parent != parent) index.put(record.copy(parent = parent))
        return node
    }

    fun discover(parent: String, module: SyncModule, kind: String, missing: Boolean) {
        for (node in children(parent)) {
            if (node.mirrorOrigin != null) continue
            val known = index.forId(node.id)
            if (known != null && (!index.recovering || known.titleHash.isNotBlank())) continue
            if (node.note.startsWith(prefix)) {
                val key = node.note.removePrefix(prefix).substringBefore('|')
                if (key.matches(Regex("[0-9a-f]{64}"))) adopt(parent, key, node)
                continue
            }
            if (!index.recovering && !missing && !inspect) continue
            val refs = children(node.id).filter { it.mirrorOrigin == null }.mapNotNull { recoverRef(it.name, scope) } +
                listOfNotNull(recoverRef(node.note, scope))
            val keys = refs.mapNotNull { ref ->
                if (ref.moduleId == module.host && ref.entityKind == kind) {
                    syncHash("${module.tag}/$kind/${ref.canonicalId}")
                } else IndexedEvent.parse(ref)?.takeIf { it.kind == kind }?.key
            }.distinct()
            check(keys.size <= 1) { MANUAL_CHANGE }
            val hash = keys.singleOrNull() ?: continue
            check(index.get(hash)?.id.let { it == null || it == node.id }) { "Duplicate managed Workflowy nodes; manual reconciliation required" }
            check(known == null || known.key == hash) { INVALID_INDEX }
            recovered.add(node.id)
            if (known == null || !node.name.contains(" #ph #")) {
                index.put(Record(hash, node.id, parent, known?.days.orEmpty(), state = "P", titleHash = titleHash(node.name)),
                    durable = false)
            }
        }
    }

    /** Preserve manually appended text. Never overwrite an unrecognised old title or note. */
    fun retainedNote(node: WorkflowyProjectionNode, record: Record, expected: String): String {
        if (node.note.startsWith(marker(record.key))) {
            return node.note.substringAfter('\n', "")
        }
        if (record.state == "P" && record.digest.isEmpty() && titleHash(node.name) in setOf(record.titleHash, record.previousTitle)) {
            val ref = recoverRef(node.note, scope)
            val module = SyncModule.entries.singleOrNull { it.host == ref?.moduleId }
            if (ref != null && module != null &&
                syncHash("${module.tag}/${ref.entityKind}/${ref.canonicalId}") == record.key
            ) return ""
        }
        val title = titleHash(node.name)
        if (record.titleHash.isNotBlank()) {
            check(title == record.titleHash || title == record.previousTitle || title == titleHash(expected)) { MANUAL_CHANGE }
            if (title == record.titleHash || record.state != "P" || !node.name.contains(" #ph #")) return node.note
        }
        if (record.state == "R" && node.name.startsWith(REMOVED)) return node.note
        // V2 hashed the title, generated note and the local start day. Test only line boundaries.
        val days = record.days.ifEmpty { setOf("") }
        val legacyTitle = v2Text(node.name)
        var end = node.note.length
        while (end >= 0) {
            val original = node.note.substring(0, end)
            fun matches(name: String, note: String) =
                days.any { syncHash(name + "\u0000" + note + "\u0000" + it) == record.digest }
            if (matches(node.name, original) || matches(legacyTitle, v2Text(original))) {
                return node.note.substring(end).trimStart('\r', '\n')
            }
            end = node.note.lastIndexOf('\n', end - 1)
        }
        check(node.name == expected && record.state == "P") { MANUAL_CHANGE }
        return node.note
    }

    private val used = hashSetOf<String>()
    private val childOrder = linkedMapOf<String, MutableList<String>>()
    private val touched = hashSetOf<String>()
    private val transferred = hashSetOf<String>()

    // An earlier transfer can have both directions on the server while the local
    // index still lacks the custom field. A section title alone is not evidence.
    fun recoverContact(source: String, target: String, part: VisiblePart) {
        fun child(parent: String, name: String) = children(parent).singleOrNull {
            it.mirrorOrigin == null && !it.completed && it.name == name && it.note.isBlank()
        }
        val group = child(source, checkNotNull(part.group)) ?: return
        val link = child(group.id, part.title) ?: return
        val reverse = child(target, "People") ?: return
        val mirror = children(reverse.id).singleOrNull { it.mirrorOrigin == source } ?: return
        transferred.addAll(listOf(group.id, link.id, reverse.id, mirror.id))
    }

    fun isTransferred(id: String) = id in transferred

    fun detail(parent: String, key: String, label: String, inspect: Boolean, priorLink: String? = null): String {
        val hash = syncHash("detail/$key")
        check(used.add(hash)) { INVALID_INDEX }
        val old = index.get(hash)
        check(old == null || old.state == "A") { INVALID_INDEX }
        val stamp = titleHash(label)
        val order = childOrder.getOrPut(parent) { mutableListOf() }
        if (!inspect && old != null && old.titleHash == stamp && old.parent == parent && old.previousTitle.isEmpty()) {
            order.add(old.id)
            return old.id
        }
        touched.add(parent)
        val node = find(parent, hash) ?: run {
            val matches = children(parent).filter { it.mirrorOrigin == null && index.forId(it.id) == null &&
                (titleHash(it.name) == stamp || it.name == priorLink) && it.note.isBlank() }
            check(matches.size <= 1) { MANUAL_CHANGE }
            if (matches.size == 1 && isTransferred(matches.single().id)) {
                matches.single()
            } else if (matches.isNotEmpty() && (index.recovering || parent in recovered || inspect)) {
                matches.single().also { recovered.add(it.id) }
            }
            else creates.create(parent, hash, "A", label)
        }
        val current = titleHash(node.name)
        check(current == stamp || current == old?.titleHash || current == old?.previousTitle ||
            (old == null && node.name == priorLink)) { MANUAL_CHANGE }
        val saved = Record(hash, node.id, parent, state = "A", titleHash = stamp)
        if (current != stamp) {
            index.put(saved.copy(previousTitle = current))
            update(parent, node, label, node.note)
        }
        index.put(saved, durable = false)
        order.add(node.id)
        return node.id
    }

    /** Retire only a known, empty, unedited location. Never delete an original.
     * Re-read both parents when a move may already have been applied. */
    fun retire(record: Record, expected: String? = null) {
        val oldArchive = existingArchive
        if (record.parent == oldArchive) return
        val node = children(record.parent).singleOrNull { it.id == record.id }
        val destination = if (node != null) {
            check(node.mirrorOrigin == null) { INVALID_INDEX }
            if (node.note.isNotBlank() || children(node.id).isNotEmpty()) return
            if (expected != null && node.name != expected) return
            if (record.state == "A" && titleHash(node.name) != record.titleHash) return
            archive().also { move(node, record.parent, it, children(it).size) }
        } else {
            check(oldArchive != null && children(oldArchive).any { it.id == record.id && it.mirrorOrigin == null }) { INVALID_INDEX }
            oldArchive
        }
        val archived = children(destination).single { it.id == record.id }
        val retired = if (record.state == "A") {
            if (archived.note.isNotBlank() || titleHash(archived.name) !in setOf(record.titleHash, titleHash(""))) return
            update(destination, archived, "", "")
            record.copy(parent = destination, titleHash = titleHash(""), previousTitle = "")
        } else record.copy(parent = destination)
        index.put(retired)
    }

    fun tidyFields() {
        val obsolete = index.records().filter { it.state == "A" && it.key !in used && it.parent != existingArchive }
        // Children must leave a retired section before deciding whether the section is empty.
        val nesting = obsolete.mapTo(hashSetOf()) { it.parent }
        obsolete.sortedBy { it.id in nesting }.forEach { retire(it) }
        for (parent in touched) order(parent, childOrder.getValue(parent))
    }
}
