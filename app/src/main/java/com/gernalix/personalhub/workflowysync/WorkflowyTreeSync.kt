package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import java.time.ZoneId
import java.util.Locale

/** Create identities first, then build links and shared views. All persistent state lives
 * in the existing profile index. The return value is the rebuildable PH navigation cache. */
internal class WorkflowyTreeSync(
    private val tree: ProjectionTree,
    private val scope: String,
    private val zone: ZoneId,
    private val calendarParent: (String) -> String = { it },
) {
    fun reconcile(
        entries: List<SyncEntry>,
        inspectDetails: Boolean = false,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): Map<String, String> {
        val byKey = entries.associateBy { it.key }
        check(byKey.size == entries.size && entries.all { it.id.isNotBlank() && it.kind in collections.getValue(it.module) }) {
            "Duplicate or invalid PH projection identities"
        }
        progress(0, entries.size)
        val nodes = WorkflowyManagedNodes(tree, scope, inspectDetails)
        val index = nodes.index
        val views = WorkflowyPlacements(nodes, calendarParent)
        val root = nodes.ensure("None", "root", "PersonalHub")
        nodes.recoverArchive()
        val folders = collections.flatMap { (module, kinds) ->
            val section = nodes.ensure(root.id, "module/${module.tag}", module.label)
            kinds.map { (kind, title) ->
                (module to kind) to nodes.ensure(section.id, "group/${module.tag}/$kind", title).id
            }
        }.toMap()
        val missing = entries.filter { index.get(syncHash(it.key)) == null }.map { it.module to it.kind }.toSet()
        for ((key, parent) in folders) nodes.discover(parent, key.first, key.second, key in missing)
        val sorted = entries.sortedWith(compareBy<SyncEntry> { it.timestamp ?: Long.MIN_VALUE }
            .thenBy { if (it.timestamp == null) it.title.lowercase(Locale.ROOT) else "" }.thenBy { it.key })
        val originals = linkedMapOf<String, WorkflowyProjectionNode>()
        val groups = mutableMapOf<String, MutableList<String>>()
        val firstPass = WorkflowyPresentation(zone, scope, byKey, emptyMap())
        for (entry in sorted) {
            val parent = folders.getValue(entry.module to entry.kind)
            val origin = nodes.origin(parent, entry, firstPass.title(entry, null, null))
            originals[entry.key] = origin
            groups.getOrPut(parent) { mutableListOf() }.add(origin.id)
        }
        index.flush()
        val ids = originals.mapValues { it.value.id }
        check(ids.values.map { it.takeLast(12) }.distinct().size == ids.size) { INVALID_INDEX }
        val renderer = WorkflowyPresentation(zone, scope, byKey, ids)
        val reverse = mutableMapOf<Pair<String, String>, String>()
        val live = ids.values.toHashSet()
        val stale = folders.flatMap { (kind, parent) ->
            index.inParent(parent).filter { it.state in setOf("S", "P", "R") && it.id !in live }
                .map { kind.first to it }
        }
        for ((position, entry) in sorted.withIndex()) {
            val node = originals.getValue(entry.key)
            val days = entry.days(zone)
            val presentation = renderer.render(entry, days.associateWith { views.day(it).dayId })
            for (part in presentation.parts) {
                if (!part.key.startsWith("contact/")) continue
                val target = part.key.removePrefix("contact/")
                if (byKey.getValue(target).related.any { byKey[it]?.kind == "person" }) continue
                val section = index.get(syncHash("detail/$target/related/person"))
                val prior = index.forId(node.id)
                if (section == null || prior?.placements.orEmpty().none { it.parent == section.id }) {
                    nodes.recoverContact(node.id, ids.getValue(target), part)
                }
            }
            val sections = mutableMapOf<String, String>()
            for (part in presentation.parts) {
                val parent = part.group?.let { label ->
                    sections.getOrPut(label) {
                        nodes.detail(node.id, "${entry.key}/section/$label", label, inspectDetails)
                    }
                } ?: node.id
                // Upgrade the matching V2 shortcut in place once the canonical ID is available.
                val priorLink = if (part.key == "ph") IndexedEvent.forEntry(entry)?.let { appLink(scope, it.ref) } else null
                nodes.detail(parent, "${entry.key}/${part.key}", part.title, inspectDetails, priorLink)
            }
            val parents = entry.related.distinct().mapNotNull { target ->
                val owner = ids[target] ?: return@mapNotNull null
                val destination = byKey.getValue(target)
                val contact = entry.kind == "person" && destination.kind == "person"
                if (contact && (entry.key == target || entry.key in destination.related)) return@mapNotNull null
                val label = if (entry.kind == "person") "People" else collections.getValue(entry.module).getValue(entry.kind)
                val section = reverse.getOrPut(target to entry.kind) {
                    nodes.detail(owner, "$target/related/${entry.kind}", label, inspectDetails)
                }
                // Only a leaf contact can contain mirrors of other contacts.
                // In contact chains a link avoids recursive mirror trees.
                if (contact && destination.related.any { byKey[it]?.kind == "person" }) {
                    nodes.detail(section, "$target/related/${entry.key}", renderer.contactLink(entry), inspectDetails)
                    return@mapNotNull null
                }
                section
            }
            views.reconcile(node, entry.module, days, parents, presentation.title)
            progress(position + 1, entries.size)
        }
        for ((module, record) in stale) {
            val node = nodes.children(record.parent).singleOrNull { it.id == record.id && it.mirrorOrigin == null }
            if (node == null && record.state == "R") continue
            check(node != null) { INVALID_INDEX }
            if (record.state != "R" || node.name.startsWith("$REMOVED #ph") || node.note.startsWith(nodes.marker(record.key))) {
                views.reconcile(node, module, emptySet(), emptyList(), REMOVED, removed = true)
            }
        }
        index.flush()
        views.finish()
        nodes.tidyFields()
        for ((_, record) in stale) nodes.retire(checkNotNull(index.get(record.key)), REMOVED)
        for ((parent, origins) in groups) nodes.order(parent, origins)
        nodes.finish()
        return ids
    }
}
