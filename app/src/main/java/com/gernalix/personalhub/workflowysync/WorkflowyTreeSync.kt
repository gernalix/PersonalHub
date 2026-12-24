package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import java.time.ZoneId
import java.time.Instant
import java.time.format.DateTimeFormatter

internal interface ProjectionTree {
    fun children(parent: String): List<WorkflowyProjectionNode>
    fun create(parent: String, name: String, note: String): WorkflowyProjectionNode
    fun update(id: String, name: String, note: String)
    fun mirror(origin: String, parent: String)
    fun removeMirror(id: String)
}

/** PH owns only marked nodes; changes never delete an origin or any user-authored descendants. */
internal class WorkflowyTreeSync(
    private val tree: ProjectionTree,
    private val scope: String,
    private val zone: ZoneId,
    private val calendarParent: (String) -> String = { it },
) {
    private val cache = mutableMapOf<String, MutableList<WorkflowyProjectionNode>>()
    private val calendarParents = mutableMapOf<String,String>()
    private fun calendar(day: String) = calendarParents.getOrPut(day) { calendarParent(day) }
    private val prefix = "PH_SYNC_V1|${syncHash(scope)}|"
    private fun marker(key: String) = prefix + syncHash(key) + "|"
    private fun children(parent: String) = cache.getOrPut(parent) { tree.children(parent).toMutableList() }
    private fun marked(parent: String, key: String): WorkflowyProjectionNode? {
        val matches = children(parent).filter { it.mirrorOrigin == null && it.note.contains(marker(key)) }
        check(matches.size <= 1) { "Duplicate managed Workflowy nodes; manual reconciliation required" }
        return matches.singleOrNull()
    }
    private fun ensure(parent: String, key: String, name: String): WorkflowyProjectionNode = marked(parent,key)
        ?: tree.create(parent,name,marker(key)+"container").also { children(parent).add(it) }
    private fun dayContainer(day: String, module: SyncModule): String {
        val root = ensure(calendar(day),"calendar/$day","PersonalHub #ph")
        return ensure(root.id,"calendar/$day/${module.tag}",module.label).id
    }
    private fun ensureMirror(day: String, origin: String, module: SyncModule) {
        val parent=dayContainer(day,module)
        val matches=children(parent).filter { it.mirrorOrigin == origin }
        check(matches.size <= 1) { "Duplicate calendar mirrors; manual reconciliation required" }
        if (matches.isEmpty()) tree.mirror(origin,parent)
    }
    private fun eraseMirror(day: String, origin: String, module: SyncModule) {
        val root=marked(calendar(day),"calendar/$day")?.id ?: return
        val parent=marked(root,"calendar/$day/${module.tag}")?.id ?: return
        children(parent).filter { it.mirrorOrigin == origin }.forEach { tree.removeMirror(it.id) }
    }
    private fun dateIn(note: String, key: String): String? {
        val header=note.substringAfter(marker(key), "").substringBefore('\n').substringBefore('<')
        return Regex("(?:^|\\|)day=([0-9]{4}-[0-9]{2}-[0-9]{2})").find(header)?.groupValues?.get(1)
    }
    private fun markup(content: String): String = content.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun guardName(content: String): String = content.replace(Regex("[\\r\\n]+"), " ").trim().ifBlank { "Entry" }
    private fun note(entry: SyncEntry, ids: Map<String,String>, pending: Boolean): String {
        val day=entry.day(zone).orEmpty()
        val links=entry.related.mapNotNull { ids[it]?.let { node -> "Related: https://workflowy.com/#/${node.takeLast(12)}" } }
        val hostModule = if (entry.module == SyncModule.FINANCE) "soldi" else entry.module.tag
        val hostLink = if (entry.kind in setOf("person","place","session","quick_event_entry","transaction"))
            listOf("Open in PersonalHub: personalhub://entity/v1/$hostModule/${entry.kind}/${android.net.Uri.encode(entry.id)}") else emptyList()
        val time=entry.timestamp?.let { listOf("Timestamp: ${Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}") }.orEmpty()
        val tags=entry.tags.takeIf { it.isNotEmpty() }?.let { listOf("Tags: ${it.joinToString(", ")}") }.orEmpty()
        val body=(time+entry.details+tags+links+hostLink).joinToString("\n")
        val digest=syncHash(entry.name(zone)+"\u0000"+body+"\u0000"+day)
        return marker(entry.key)+"day=$day|hash=$digest|"+(if (pending) "pending" else "synced")+"\n"+body
    }
    fun reconcile(entries: List<SyncEntry>) {
        check(entries.map { it.key }.distinct().size == entries.size) { "Duplicate PH projection identities" }
        val root=ensure("None","root","PersonalHub #ph")
        val modules=SyncModule.entries.associateWith { ensure(root.id,"module/${it.tag}",it.label).id }
        val groups = mapOf(
            SyncModule.PEOPLE to mapOf("person" to "Directory", "initiative" to "Initiatives"),
            SyncModule.TIMER to mapOf("session" to "Sessions", "quick_event_entry" to "Quick events"),
            SyncModule.PLACES to mapOf("place" to "Saved places", "visit" to "Visits"),
            SyncModule.FINANCE to mapOf("transaction" to "Transactions"),
            SyncModule.SEX to mapOf("encounter" to "Encounters"),
        ).flatMap { (module,kinds) -> kinds.map { (kind,label) -> (module to kind) to ensure(modules.getValue(module), "group/${module.tag}/$kind",label).id } }.toMap()
        val ids=mutableMapOf<String,String>()
        // Directory origins are written first, so event notes can link to their native nodes.
        for (entry in entries.sortedWith(compareBy<SyncEntry> { it.timestamp != null }.thenBy { it.module.ordinal }.thenBy { it.timestamp }.thenBy { it.key })) {
            val parent=groups.getValue(entry.module to entry.kind)
            val day=entry.day(zone)
            var node=marked(parent,entry.key)
            val desired=note(entry,ids,false)
            val desiredHeader=desired.substringBefore('\n')
            if (node == null) {
                node=tree.create(parent,guardName(entry.name(zone)),note(entry,ids,day != null)).also { children(parent).add(it) }
            }
            ids[entry.key]=node.id
            if (node.note.contains(desiredHeader)) continue
            val previousDay=dateIn(node.note,entry.key)
            if (day != null) ensureMirror(day,node.id,entry.module)
            if (previousDay != null && previousDay != day) eraseMirror(previousDay,node.id,entry.module)
            tree.update(node.id,markup(guardName(entry.name(zone))),desired)
        }
        // Stale records remain as empty tombstone origins so manually-added child nodes survive.
        val activeMarkers=entries.map { marker(it.key) }.toSet()
        for ((group,parent) in groups) {
            val module = group.first
            for (node in children(parent)) {
                if (node.mirrorOrigin != null || !node.note.contains(prefix)) continue
                // Only entry nodes whose full marker matches the expected fixed-length framing.
                val match=Regex(Regex.escape(prefix)+"[0-9a-f]{64}\\|").find(node.note) ?: continue
                val oldMarker=match.value
                if (oldMarker in activeMarkers) continue
                if (node.note.contains(oldMarker+"removed")) continue
                val previousDay=Regex("(?:^|\\|)day=([0-9]{4}-[0-9]{2}-[0-9]{2})").find(node.note.substring(match.range.last+1).substringBefore('\n').let { "|$it" })?.groupValues?.get(1)
                previousDay?.let { eraseMirror(it,node.id,module) }
                tree.update(node.id,"Removed from PH #ph #${module.tag}",oldMarker+"removed")
            }
        }
    }
}
