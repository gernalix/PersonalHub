package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode

/** The only place where machine metadata is visible. The PH content tree and
 * its calendar mirrors never need to display it. Pages are bounded; the
 * remote index survives app reinstall, database restore and credential changes. */
internal class WorkflowySyncIndex(
    private val tree: ProjectionTree,
    scope: String,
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

    /** P = pending, S = synced, R = removed, C = container.
     * Pending days include EVERY location where a mirror may exist after a
     * lost HTTP response; they are reduced only after successful reconciliation. */
    data class Record(
        val key: String, val id: String, val parent: String,
        val days: Set<String> = emptySet(), val digest: String = "", val state: String = "P",
    ) {
        fun encode() = listOf(key, id, parent, days.sorted().joinToString("+"), digest, state).joinToString(",")
    }

    private data class Page(val bucket: String, val number: Int, var id: String?, val records: MutableMap<String,Record>, var dirty: Boolean=false)
    private val prefix = "PH_SYNC_INDEX_V2|${syncHash(scope)}|"
    private val pages = mutableListOf<Page>()
    private val byKey = mutableMapOf<String,Page>()
    private val byId = mutableMapOf<String,String>()
    private val root: WorkflowyProjectionNode
    private var registeredPages = emptySet<String>()
    private var registeredRoot: String? = null

    init {
        val anchors=rootNodes.filter { it.mirrorOrigin==null && (it.note==prefix+"index" || it.note.startsWith(prefix+"index|")) }
        check(anchors.size<=1) { INVALID }
        // The root ID in each anchor is a small discovery record. Distinguish
        // another profile's fully migrated tree from a genuinely missing index,
        // without reading any other profile's content or its index pages.
        val claimedByOtherProfiles=rootNodes.mapNotNull { node ->
            if (node.mirrorOrigin!=null || node.note.startsWith(prefix)) null
            else Regex("^PH_SYNC_INDEX_V2\\|[0-9a-f]{64}\\|index\\|([^|]+)\\|")
                .find(node.note)?.groupValues?.get(1)?.takeIf(UUID::matches)
        }.toSet()
        fun unknownCleanRoot() = rootNodes.any { it.mirrorOrigin==null && it.name=="PersonalHub #ph" &&
            !it.note.startsWith("PH_SYNC_V1|") && it.id !in claimedByOtherProfiles }
        // Never start a second managed tree when this scope's index is missing.
        // A visible V1 root proves that its origins can instead be adopted.
        if (anchors.isEmpty() && rootNodes.none { it.mirrorOrigin==null && it.note.startsWith(legacyRootMarker) }) {
            check(!unknownCleanRoot()) { INVALID }
        }
        root=anchors.singleOrNull() ?: tree.create("None",NAME,prefix+"index")
        val manifest=root.note.removePrefix(prefix+"index").removePrefix("|")
        if (manifest.isNotEmpty()) {
            val fields=manifest.split("|",limit=2)
            check(fields.size==2) { INVALID }
            registeredRoot=fields[0].takeIf { it.isNotEmpty() }
            registeredPages=fields[1].split(",").filter { it.isNotEmpty() }.toSet()
        }
        check((registeredRoot==null || UUID.matches(registeredRoot.orEmpty())) && registeredPages.all(UUID::matches)) { INVALID }
        for (node in tree.children(root.id)) {
            if (node.mirrorOrigin!=null) continue
            if (!node.note.startsWith(prefix+"page|")) {
                check(!node.name.startsWith("Index ")) { INVALID }
                continue // user-authored non-index children are not owned by PH
            }
            val parts=node.note.removePrefix(prefix+"page|").split("|",limit=4)
            check(parts.size==4 && parts[0].matches(Regex("[0-9a-f]")) && parts[1].toIntOrNull()?.let { it>=0 }==true) { INVALID }
            val number=parts[1].toInt()
            check(pages.none { it.bucket==parts[0] && it.number==number }) { INVALID }
            check(HASH.matches(parts[2]) && syncHash(parts[3])==parts[2]) { INVALID }
            val page=Page(parts[0],number,node.id,linkedMapOf())
            for (line in parts[3].split(";").filter { it.isNotEmpty() }) {
                val fields=line.split(",")
                check(fields.size==6) { INVALID }
                val record=Record(fields[0],fields[1],fields[2],fields[3].split("+").filter { it.isNotEmpty() }.toSet(),fields[4],fields[5])
                validate(record)
                check(record.key.startsWith(page.bucket) && record.key !in byKey && record.id !in byId) { INVALID }
                page.records[record.key]=record
                byKey[record.key]=page
                byId[record.id]=record.key
            }
            check(page.records.size<=PAGE_SIZE) { INVALID }
            pages.add(page)
        }
        val actual=pages.mapNotNull { it.id }.toSet()
        check(actual.containsAll(registeredPages)) { INVALID }
        val mappedRoot=get(syncHash("root"))
        check(registeredRoot==null || (mappedRoot!=null && mappedRoot.id==registeredRoot && mappedRoot.state=="C" && mappedRoot.parent=="None")) { INVALID }
        if (mappedRoot==null && rootNodes.none { it.mirrorOrigin==null && it.note.startsWith(legacyRootMarker) }) {
            check(!unknownCleanRoot()) { INVALID }
        }
        // A crash after creating a page but before registering its ID is safe:
        // the transient legacy markers have not been removed yet.
        registerPages()
    }

    private fun validate(r: Record) {
        check(HASH.matches(r.key) && UUID.matches(r.id) &&
            (UUID.matches(r.parent) || DATE.matches(r.parent) || r.parent=="None") &&
            r.days.all(DATE::matches) && (r.digest.isEmpty() || HASH.matches(r.digest)) &&
            r.state in setOf("C","P","S","R") &&
            (r.state!="C" || (r.days.isEmpty() && r.digest.isEmpty())) &&
            (r.state!="S" || (r.days.size<=2 && r.digest.isNotEmpty())) &&
            (r.state!="R" || r.days.isEmpty())) { INVALID }
    }
    fun get(key: String): Record? = byKey[key]?.records?.get(key)
    fun inParent(parent: String): List<Record> = pages.flatMap { it.records.values }.filter { it.parent==parent }

    /** Write the identity and recovery state BEFORE altering the content node.
     * Final states can be coalesced because the durable pending state is sufficient for retry. */
    fun put(r: Record, durable: Boolean=true) {
        validate(r)
        val old=get(r.key)
        check(old==null || old.id==r.id) { INVALID }
        check(byId[r.id]==null || byId[r.id]==r.key) { INVALID }
        if (old==r) {
            if (durable) byKey[r.key]?.let(::persist)
            return
        }
        val bucket=r.key.take(1)
        val page=byKey[r.key] ?: pages.firstOrNull { it.bucket==bucket && it.records.size<PAGE_SIZE }
            ?: Page(bucket,(pages.filter { it.bucket==bucket }.maxOfOrNull { it.number } ?: -1)+1,null,linkedMapOf()).also { pages.add(it) }
        page.records[r.key]=r
        byKey[r.key]=page
        byId[r.id]=r.key
        page.dirty=true
        if (durable) persist(page)
    }

    private fun persist(page: Page) {
        if (!page.dirty) return
        val payload=page.records.values.sortedBy { it.key }.joinToString(";") { it.encode() }
        val note=prefix+"page|${page.bucket}|${page.number}|${syncHash(payload)}|"+payload
        val name="Index ${page.bucket}-${page.number+1}"
        val id=page.id
        if (id==null) {
            page.id=tree.create(root.id,name,note).id
        } else tree.update(id,name,note)
        registerPages()
        page.dirty=false
    }

    private fun registerPages() {
        val ids=pages.mapNotNull { it.id }.toSet()
        val claimedRoot=get(syncHash("root"))?.id
        if (ids==registeredPages && claimedRoot==registeredRoot) return
        tree.update(root.id,NAME,prefix+"index|"+claimedRoot.orEmpty()+"|"+ids.sorted().joinToString(","))
        registeredPages=ids
        registeredRoot=claimedRoot
    }

    fun flush() = pages.forEach(::persist)
}
