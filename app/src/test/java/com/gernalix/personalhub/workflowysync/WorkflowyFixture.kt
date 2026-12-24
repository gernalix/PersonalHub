package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal val zone = ZoneId.of("Europe/Copenhagen")
internal val person = SyncEntry(SyncModule.PEOPLE, "person", "p", "Synthetic person", tags = listOf("friend"))
internal val place = SyncEntry(SyncModule.PLACES, "place", "l", "Synthetic cafe")
internal val event = SyncEntry(SyncModule.FINANCE, "transaction", "tx", "Synthetic transaction",
    Instant.parse("2026-12-23T09:00:00Z").toEpochMilli(), listOf(SyncField("account", "Test account")), related = listOf(person.key))
internal val initiative = SyncEntry(SyncModule.PEOPLE, "initiative", "1", "SELF",
    Instant.parse("2026-12-23T01:51:00Z").toEpochMilli(), related = listOf(person.key))

internal class MemoryJournal : WorkflowyJournal {
    val rows = linkedMapOf<String, String>()
    override fun read(part: String) = rows[part]
    override fun write(part: String, value: String) { rows[part] = value }
}

/** Models the API (including mirror_ids on an original), independently ordered
 * locations, a mounted profile, and a response lost after the write took effect. */
internal class FakeTree : ProjectionTree {
    override var journal = MemoryJournal()
    val nodes = linkedMapOf<String, WorkflowyProjectionNode>()
    val parents = linkedMapOf<String, String>()
    private val order = mutableMapOf<String, MutableList<String>>()
    private val remoteDays = mutableMapOf<String, String>()
    val reads = mutableListOf<String>()
    private var next = 0
    var writes = 0
    var failAt = -1
    var failAction = ""
    var beforePost = false
    private fun changed(action: String) {
        writes++
        if (failAt == writes || failAction == action) {
            failAction = ""
            failAt = -1
            error("simulated lost $action response")
        }
    }
    private fun id() = "00000000-0000-0000-0000-%012x".format(Locale.ROOT, ++next)
    private fun siblings(parent: String) = order.getOrPut(parent) { mutableListOf() }
    override fun children(parent: String): List<WorkflowyProjectionNode> {
        reads += parent
        return siblings(parent).map { nodes.getValue(it) }.map { n ->
            n.mirrorOrigin?.let { origin -> nodes.getValue(origin).let { n.copy(name = it.name, note = it.note) } } ?: n
        }
    }
    override fun dayId(day: String) = remoteDays[day]
    fun nativeDay(date: String): String = create("calendar", "Existing day", "").id.also { remoteDays[date] = it }

    private fun add(parent: String, node: WorkflowyProjectionNode) {
        nodes[node.id] = node
        parents[node.id] = parent
        siblings(parent).add(node.id)
    }
    override fun create(parent: String, name: String, note: String): WorkflowyProjectionNode {
        if (beforePost) { beforePost = false; error("offline before request") }
        val node = WorkflowyProjectionNode(id(), name, note, null)
        add(parent, node)
        changed("create")
        return node
    }
    override fun update(id: String, name: String, note: String) {
        val old = nodes.getValue(id)
        check(old.mirrorOrigin == null)
        nodes[id] = old.copy(name = name, note = note)
        changed("update")
    }
    override fun mirror(origin: String, parent: String): String {
        check(nodes.getValue(origin).mirrorOrigin == null)
        val node = nodes.getValue(origin).copy(id = id(), mirrorOrigin = origin)
        add(parent, node)
        changed("mirror")
        return node.id
    }
    override fun removeMirror(id: String) {
        check(nodes.getValue(id).mirrorOrigin != null)
        nodes.remove(id)
        siblings(parents.getValue(id)).remove(id)
        parents.remove(id)
        changed("delete")
    }
    override fun move(id: String, parent: String, position: Int) {
        val previous = parents.getValue(id)
        check(siblings(previous).remove(id))
        siblings(parent).add(position, id)
        parents[id] = parent
        changed("move")
    }
    override fun complete(id: String) {
        nodes[id] = nodes.getValue(id).copy(completed = true)
        changed("complete")
    }
    fun roots() = children("None").filter { it.name == "PersonalHub" }
    fun originals() = nodes.values.filter { it.mirrorOrigin == null }
    fun mirrors() = nodes.values.filter { it.mirrorOrigin != null }
    fun title(id: String) = nodes.getValue(id).name
    fun calendar(date: String) = children(remoteDays[date] ?: date).single { it.name == "PersonalHub" }.id
    fun timeline(day: String) = children(calendar(day)).filter { it.mirrorOrigin != null }
    fun sync(vararg rows: SyncEntry, profile: String = "profile", inspect: Boolean = false) =
        WorkflowyTreeSync(this, profile, zone).reconcile(rows.toList(), inspect)
    fun noChanges(vararg rows: SyncEntry) {
        val before = writes
        sync(*rows, inspect = true)
        org.junit.Assert.assertEquals(before, writes)
    }
}
