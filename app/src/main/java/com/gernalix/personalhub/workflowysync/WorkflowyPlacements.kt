package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import com.gernalix.personalhub.workflowysync.WorkflowySyncIndex.Placement
import com.gernalix.personalhub.workflowysync.WorkflowySyncIndex.Record

internal data class Timeline(val parent: String, val dayId: String)

/** Calendar and inverse views use actual location IDs. The only DELETE allowed here
 * is a verified PH-owned mirror, never a referenced original or a user sibling. */
internal class WorkflowyPlacements(
    private val nodes: WorkflowyManagedNodes,
    private val calendarParent: (String) -> String,
) {
    private val days = mutableMapOf<String, Timeline>()
    private val formerGroups = mutableMapOf<String, String>()
    private val order = mutableMapOf<String, MutableList<String>>()

    fun day(date: String): Timeline = days.getOrPut(date) {
        val lookup = calendarParent(date)
        val saved = nodes.index.get(syncHash("calendar/$date"))
        if (!nodes.inspect && !nodes.index.recovering && saved != null && saved.state == "C" &&
            saved.parent.length == 36 && (lookup == date || lookup == saved.parent) && saved.titleHash.isNotBlank()
        ) return@getOrPut Timeline(saved.id, saved.parent)
        val parent = if (lookup == date) nodes.tree.dayId(date) ?: date else lookup
        val root = nodes.ensure(parent, "calendar/$date", "PersonalHub")
        // A date target can materialise a native Workflowy day on the first write.
        val id = if (parent == date) nodes.tree.dayId(date) ?: root.id else parent
        Timeline(root.id, id)
    }

    private fun legacyGroup(date: String, module: SyncModule): String? {
        val key = "calendar/$date/${module.tag}"
        val hash = syncHash(key)
        val root = day(date).parent
        val existing = nodes.index.get(hash)
        if (existing != null && existing.parent != root) return null
        if (existing == null && nodes.children(root).none { it.note.startsWith(nodes.marker(hash)) }) return null
        formerGroups[hash] = module.label
        if (existing != null && nodes.children(root).none { it.id == existing.id }) return null
        val old = nodes.ensure(root, key, module.label)
        return old.id
    }

    private fun match(parent: String, origin: String): WorkflowyProjectionNode? {
        val hits = nodes.children(parent).filter { it.mirrorOrigin == origin }
        check(hits.size <= 1) { "Duplicate calendar mirrors; manual reconciliation required" }
        return hits.singleOrNull()
    }

    private fun observe(record: Record, module: SyncModule, desired: Map<String, Boolean>): List<Placement> {
        val known = record.placements.associateBy { it.parent }
        val former = if (record.titleHash.isEmpty() || record.state == "P") {
            record.days.mapNotNull { legacyGroup(it, module) }.toSet()
        } else emptySet()
        return (known.keys + former + desired.keys).mapNotNull { parent ->
            val previous = known[parent]
            val node = match(parent, record.id)
            val calendar = desired[parent] ?: previous?.calendar ?: true
            when {
                node == null && parent !in desired -> null
                node == null -> Placement(parent, calendar = calendar)
                previous != null -> {
                    check(previous.id.isBlank() || previous.id == node.id) { MANUAL_CHANGE }
                    previous.copy(id = node.id)
                }
                // V1/V2 placed copies under a managed per-module container.
                parent in former -> Placement(parent, node.id, calendar = true)
                // Reattach a verified pair or rebuild the sole matching location on recovery.
                // Never take ownership of extra user mirrors.
                parent in desired -> Placement(parent, node.id, calendar,
                    owned = nodes.index.recovering || nodes.isTransferred(node.id))
                else -> null
            }
        }.sortedBy { it.parent }
    }

    private fun apply(origin: String, observed: List<Placement>, desired: Map<String, Boolean>): List<Placement> {
        val obsolete = observed.filter { it.parent !in desired && it.owned && it.id.isNotBlank() }.toMutableList()
        val resolved = observed.filter { it.parent in desired }.map { location ->
            val parent = location.parent
            val stable = if (location.id.isNotBlank()) location else {
                val previous = if (location.calendar) obsolete.firstOrNull { it.calendar } else null
                val id = if (previous != null) {
                    obsolete.remove(previous)
                    val mirror = checkNotNull(match(previous.parent, origin))
                    check(mirror.id == previous.id) { INVALID_INDEX }
                    nodes.move(mirror, previous.parent, parent, nodes.children(parent).size)
                    mirror.id
                } else {
                    val created = nodes.tree.mirror(origin, parent)
                    nodes.children(parent).add(WorkflowyProjectionNode(created, "", "", origin))
                    created
                }
                location.copy(id = id)
            }
            if (stable.owned) order.getOrPut(parent) { mutableListOf() }.add(stable.id)
            stable
        }
        for (prior in obsolete) {
            val node = match(prior.parent, origin) ?: continue
            check(node.id == prior.id && node.mirrorOrigin == origin) { INVALID_INDEX }
            nodes.tree.removeMirror(node.id)
            nodes.children(prior.parent).removeAll { it.id == node.id }
        }
        return resolved
    }

    fun reconcile(
        node: WorkflowyProjectionNode,
        module: SyncModule,
        targetDays: Set<String>,
        reverseParents: List<String>,
        name: String,
        removed: Boolean = false,
    ) {
        val record = checkNotNull(nodes.index.forId(node.id))
        val note = nodes.retainedNote(node, record, name)
        val desired = linkedMapOf<String, Boolean>()
        targetDays.forEach { desired[day(it).parent] = true }
        reverseParents.forEach { desired[it] = false }
        check(desired.size == targetDays.size + reverseParents.size) { "Ambiguous Workflowy calendar day" }
        val digest = if (removed) "" else syncHash(name + "\u0000" + note + "\u0000" + targetDays.minOrNull().orEmpty())
        val sameTitle = node.name == name || comparableTitle(node.name) == comparableTitle(name)
        // Observation also includes old locations that still need to be removed.
        // A relationship can disappear without changing the title or any date.
        val sameLocations = record.placements.size == desired.size &&
            record.placements.all { it.id.isNotEmpty() && desired[it.parent] == it.calendar }
        if (!nodes.inspect && !nodes.index.recovering && !removed && record.state == "S" &&
            record.titleHash == titleHash(name) && record.digest == digest && record.days == targetDays &&
            sameLocations && sameTitle && node.note == note
        ) {
            record.placements.filter { it.owned }.forEach { order.getOrPut(it.parent) { mutableListOf() }.add(it.id) }
            return
        }
        val placements = observe(record, module, desired)
        val next = record.copy(
            days = targetDays,
            digest = digest,
            state = if (removed) "R" else "S",
            titleHash = titleHash(name), previousTitle = "", placements = placements,
        )
        if (record == next && sameLocations && sameTitle && node.note == note) {
            placements.filter { it.owned }.forEach { order.getOrPut(it.parent) { mutableListOf() }.add(it.id) }
            return
        }
        // Include both the old and new parent before moving, creating or retiring a location.
        nodes.index.put(record.copy(days = record.days + targetDays, state = "P", placements = placements,
            titleHash = titleHash(name), previousTitle = titleHash(node.name)))
        val final = apply(node.id, placements, desired)
        nodes.update(record.parent, node, name, note)
        nodes.index.put(next.copy(placements = final), durable = false)
    }

    fun finish() {
        for ((parent, ids) in order) nodes.order(parent, ids)
        // A crash after the last move must not strand an empty per-module section.
        for ((date, timeline) in days) for (module in SyncModule.entries) {
            val hash = syncHash("calendar/$date/${module.tag}")
            if (nodes.index.get(hash)?.parent == timeline.parent) formerGroups[hash] = module.label
        }
        for ((key, title) in formerGroups) nodes.retire(checkNotNull(nodes.index.get(key)), title)
    }
}
