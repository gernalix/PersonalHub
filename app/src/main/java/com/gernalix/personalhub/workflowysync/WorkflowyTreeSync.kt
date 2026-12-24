package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import java.time.ZoneId
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal interface ProjectionTree {
    fun children(parent: String): List<WorkflowyProjectionNode>
    fun create(parent: String, name: String, note: String): WorkflowyProjectionNode
    fun update(id: String, name: String, note: String)
    fun mirror(origin: String, parent: String)
    fun removeMirror(id: String)
}

/** Reconcile visible PH origins in place. V1 headers are retained until
 * their identity and pending state are durable in the separate V2 index.
 * Never delete origins or user-authored descendants. */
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
    private lateinit var index: WorkflowySyncIndex
    private val invalid = "Invalid Workflowy sync metadata; manual reconciliation required"

    private fun legacy(parent: String, marker: String): WorkflowyProjectionNode? {
        val matches=children(parent).filter { it.mirrorOrigin==null && it.note.startsWith(marker) }
        check(matches.size<=1) { "Duplicate managed Workflowy nodes; manual reconciliation required" }
        return matches.singleOrNull()
    }

    private fun find(parent: String, hash: String): WorkflowyProjectionNode? {
        val old=legacy(parent,prefix+hash+"|")
        val mapped=index.get(hash) ?: return old
        val node=children(parent).singleOrNull { it.id==mapped.id && it.mirrorOrigin==null }
        check(node!=null && (old==null || old.id==node.id)) { invalid }
        return node
    }

    private fun updated(parent: String, node: WorkflowyProjectionNode, name: String, note: String): WorkflowyProjectionNode {
        tree.update(node.id,name,note)
        val next=node.copy(name=name,note=note)
        val items=children(parent)
        val i=items.indexOfFirst { it.id==node.id }
        if (i>=0) items[i]=next
        return next
    }

    private fun ensure(parent: String, key: String, name: String): WorkflowyProjectionNode {
        val hash=syncHash(key)
        val mark=marker(key)
        val node=find(parent,hash) ?: tree.create(parent,name,mark+"container").also { children(parent).add(it) }
        val existing=index.get(hash)
        check(existing==null || existing.state=="C") { invalid }
        if (existing==null) index.put(WorkflowySyncIndex.Record(hash,node.id,parent,state="C"))
        // Preserve any manually appended note on a container.
        val legacyText=mark+"container"
        return if (node.note.contains(legacyText)) updated(parent,node,node.name,node.note.replaceFirst(legacyText,"").trimStart('\n','\r')) else node
    }

    private fun dayContainer(day: String, module: SyncModule): String {
        val root=ensure(calendar(day),"calendar/$day","PersonalHub #ph")
        return ensure(root.id,"calendar/$day/${module.tag}",module.label).id
    }
    private fun ensureMirror(day: String, origin: String, module: SyncModule) {
        val parent=dayContainer(day,module)
        val matches=children(parent).filter { it.mirrorOrigin==origin }
        check(matches.size<=1) { "Duplicate calendar mirrors; manual reconciliation required" }
        if (matches.isEmpty()) tree.mirror(origin,parent)
    }
    private fun eraseMirror(day: String, origin: String, module: SyncModule) {
        val calendar=calendar(day)
        find(calendar,syncHash("calendar/$day")) ?: return
        val root=ensure(calendar,"calendar/$day","PersonalHub #ph").id
        find(root,syncHash("calendar/$day/${module.tag}")) ?: return
        val parent=ensure(root,"calendar/$day/${module.tag}",module.label).id
        children(parent).filter { it.mirrorOrigin==origin }.forEach { tree.removeMirror(it.id) }
    }
    private fun legacyDay(note: String, hash: String): String? {
        val header=note.substringAfter(prefix+hash+"|","").substringBefore('\n').substringBefore('<')
        return Regex("(?:^|\\|)day=([0-9]{4}-[0-9]{2}-[0-9]{2})").find(header)?.groupValues?.get(1)
    }

    private fun markup(content: String): String = content.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")
    private fun dateTag(time: ZonedDateTime): String {
        val label=time.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' HH:mm",Locale.ENGLISH))
        // Exact markup round-tripped through the authorized Workflowy API:
        // native date/time tags keep the user's preferred display and search.
        return "<time startYear=\"${time.year}\" startMonth=\"${time.monthValue}\" startDay=\"${time.dayOfMonth}\" startHour=\"${time.hour}\" startMinute=\"${time.minute}\">${markup(label)}</time>"
    }
    private fun time(value: Long) = Instant.ofEpochMilli(value).atZone(zone)
    private fun title(entry: SyncEntry): String {
        val name=entry.title.replace(Regex("[\\r\\n\\t]+")," ").trim().ifBlank { entry.kind }.take(350)
        val tags=entry.tags.map { it.trim().replace(Regex("[^\\p{L}\\p{N}_-]+"),"_").trim('_') }
            .filter { it.isNotBlank() }.distinct().sorted().joinToString("") { " #"+markup(it.take(80)) }
        val date=entry.timestamp?.let { start ->
            dateTag(time(start))+(entry.endTimestamp?.let { " → "+dateTag(time(it)) } ?: "")+" · "
        }.orEmpty()
        return date+"<b>"+markup(name)+"</b> #ph #${entry.module.tag}"+tags
    }
    private fun link(url: String, label: String) = "<a href=\"${markup(url)}\">${markup(label)}</a>"
    private fun detail(line: String): String {
        val split=line.indexOf(": ")
        if (split<0) return markup(line)
        val label=line.substring(0,split)
        val value=line.substring(split+2)
        val parsed=if (label in setOf("End","Expected end","Archived"))
            runCatching { OffsetDateTime.parse(value).atZoneSameInstant(zone) }.getOrNull() else null
        val body=when {
            parsed!=null -> dateTag(parsed)+if (parsed.second!=0 || parsed.nano!=0) " · "+markup(parsed.format(DateTimeFormatter.ofPattern("HH:mm:ss"))) else ""
            label=="Existing Workflowy link" && value.startsWith("https://workflowy.com/#/") -> link(value,"Open linked node")
            else -> markup(value)
        }
        return "<b>"+markup(label)+":</b> "+body
    }
    private fun note(entry: SyncEntry, ids: Map<String,String>, entriesByKey: Map<String,SyncEntry>): String {
        val links=entry.related.mapNotNull { key -> ids[key]?.let { node ->
            val related=entriesByKey[key]
            val label=when (related?.kind) { "person" -> "Person"; "place" -> "Place"; else -> "Related" }
            link("https://workflowy.com/#/${node.takeLast(12)}",label+": "+(related?.title ?: "Open node"))
        } }
        val hostModule=if (entry.module==SyncModule.FINANCE) "soldi" else entry.module.tag
        val hostLink=if (entry.kind in setOf("person","place","session","quick_event_entry","transaction"))
            listOf(link("personalhub://entity/v1/$hostModule/${entry.kind}/${android.net.Uri.encode(entry.id)}","Open in PersonalHub")) else emptyList()
        val startLabel=if (entry.kind in setOf("session","encounter")) "Exact start" else "Exact time"
        val exact=listOf(startLabel to entry.timestamp,"Exact end" to entry.endTimestamp).mapNotNull { (label,value) ->
            value?.let(::time)?.takeIf { it.second!=0 || it.nano!=0 }?.let {
                "<b>$label:</b> "+markup(it.format(DateTimeFormatter.ofPattern("HH:mm:ss")))
            }
        }
        // Tag values are already visible in the title; don't duplicate them in notes.
        return (exact+entry.details.map(::detail)+links+hostLink).joinToString("\n")
    }

    private fun adopt(parent: String, hash: String, node: WorkflowyProjectionNode, durable: Boolean=true): WorkflowySyncIndex.Record {
        index.get(hash)?.let { existing ->
            check(existing.id==node.id && existing.parent==parent && existing.state!="C") { invalid }
            return existing
        }
        val previous=legacyDay(node.note,hash)
        val removed=node.note.contains(prefix+hash+"|removed")
        return WorkflowySyncIndex.Record(hash,node.id,parent,
            days=if (removed) emptySet() else setOfNotNull(previous),
            state=if (removed) "R" else "P").also { index.put(it,durable=durable) }
    }

    fun reconcile(entries: List<SyncEntry>) {
        check(entries.map { it.key }.distinct().size==entries.size) { "Duplicate PH projection identities" }
        index=WorkflowySyncIndex(tree,scope,children("None"),marker("root"))
        val root=ensure("None","root","PersonalHub #ph")
        val modules=SyncModule.entries.associateWith { ensure(root.id,"module/${it.tag}",it.label).id }
        val groups=mapOf(
            SyncModule.PEOPLE to mapOf("person" to "Directory","initiative" to "Initiatives"),
            SyncModule.TIMER to mapOf("session" to "Sessions","quick_event_entry" to "Quick events"),
            SyncModule.PLACES to mapOf("place" to "Saved places","visit" to "Visits"),
            SyncModule.FINANCE to mapOf("transaction" to "Transactions"),
            SyncModule.SEX to mapOf("encounter" to "Encounters"),
        ).flatMap { (module,kinds) -> kinds.map { (kind,label) -> (module to kind) to ensure(modules.getValue(module),"group/${module.tag}/$kind",label).id } }.toMap()
        val ids=mutableMapOf<String,String>()
        val activeHashes=entries.map { syncHash(it.key) }.toSet()
        val entriesByKey=entries.associateBy { it.key }
        // Directory origins are written first so event notes can link to them.
        for (entry in entries.sortedWith(compareBy<SyncEntry> { it.timestamp!=null }.thenBy { it.module.ordinal }.thenBy { it.timestamp }.thenBy { it.key })) {
            val parent=groups.getValue(entry.module to entry.kind)
            val hash=syncHash(entry.key)
            val day=entry.day(zone)
            val endDay=entry.endTimestamp?.takeIf { end -> entry.timestamp?.let { end>=it }==true }?.let { time(it).toLocalDate().toString() }
            val desiredDays=setOfNotNull(day,endDay)
            val node=find(parent,hash) ?: tree.create(parent,"PersonalHub · syncing",marker(entry.key)+"day=${day.orEmpty()}|pending").also { children(parent).add(it) }
            ids[entry.key]=node.id
            val record=adopt(parent,hash,node,durable=false)
            val name=title(entry)
            val note=note(entry,ids,entriesByKey)
            val digest=syncHash(name+"\u0000"+note+"\u0000"+day.orEmpty())
            if (record.state=="S" && record.digest==digest && !node.note.startsWith(marker(entry.key))) continue
            // Pending state is durable BEFORE mirror or note changes. Carry both
            // original and target days across interrupted retries or date edits.
            val pending=record.copy(days=record.days+desiredDays,digest=digest,state="P")
            index.put(pending)
            for (target in desiredDays.sorted()) ensureMirror(target,node.id,entry.module)
            for (previous in pending.days-desiredDays) eraseMirror(previous,node.id,entry.module)
            updated(parent,node,name,note)
            index.put(pending.copy(days=desiredDays,state="S"),durable=false)
        }

        for ((group,parent) in groups) {
            val module=group.first
            // Adopt legacy tombstones and stale records as well; do not orphan
            // their identities, even when they are absent from this snapshot.
            for (node in children(parent).toList()) {
                if (node.mirrorOrigin!=null || !node.note.startsWith(prefix)) continue
                val match=Regex(Regex.escape(prefix)+"([0-9a-f]{64})\\|").find(node.note) ?: continue
                val hash=match.groupValues[1]
                if (hash !in activeHashes) adopt(parent,hash,node)
            }
            for (record in index.inParent(parent)) {
                if (record.key in activeHashes || record.state=="C") continue
                val node=find(parent,record.key) ?: error(invalid)
                if (record.state=="R" && !node.note.startsWith(prefix+record.key+"|")) continue
                val pending=record.copy(digest="",state="P")
                index.put(pending)
                for (day in pending.days) eraseMirror(day,node.id,module)
                updated(parent,node,"Removed from PH #ph #${module.tag}","")
                index.put(pending.copy(days=emptySet(),state="R"),durable=false)
            }
        }
        index.flush()
    }
}
