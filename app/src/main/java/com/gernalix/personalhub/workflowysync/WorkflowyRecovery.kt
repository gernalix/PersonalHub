package com.gernalix.personalhub.workflowysync

import android.net.Uri
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import com.gernalix.personalhub.workflowysync.WorkflowySyncIndex.Record

internal fun scopedUri(scope: String, ref: HubEntityRef): Uri =
    HubDeepLinkContract.entityUri(ref).buildUpon()
        .appendQueryParameter("profile", syncHash(scope)).build()

internal fun appLink(scope: String, ref: HubEntityRef): String =
    "<a href=\"${scopedUri(scope, ref)}\">Open in PersonalHub</a>"

internal fun homeLink(scope: String, page: String = "home") = appLink(scope, HubEntityRef("hub", "workflowy", page))

/** Some V2 events have a stable key in the profile index but no exported PH
 * permalink. Look them up in the same opt-in projection as the day view. */
internal data class IndexedEvent(val kind: String, val key: String) {
    val ref get() = HubEntityRef("hub", "workflowy", "$kind-$key")

    fun resolve(entries: List<SyncEntry>): SyncEntry? = entries.singleOrNull {
        it.kind == kind && syncHash(it.key) == key
    }

    companion object {
        private val path = Regex("""(initiative|visit)-([0-9a-f]{64})""")

        fun parse(ref: HubEntityRef): IndexedEvent? {
            if (ref.moduleId != "hub" || ref.entityKind != "workflowy") return null
            val match = path.matchEntire(ref.canonicalId) ?: return null
            return IndexedEvent(match.groupValues[1], match.groupValues[2])
        }

        fun forEntry(entry: SyncEntry): IndexedEvent? = when (entry.kind) {
            "initiative", "visit" -> IndexedEvent(entry.kind, syncHash(entry.key))
            else -> null
        }
    }
}

internal fun hasHomeLink(note: String) = Regex(
    """<a href="personalhub://entity/v1/hub/workflowy/home\?profile=[0-9a-f]{64}">Open in PersonalHub</a>""",
).containsMatchIn(note)

/** Accept only our canonical, profile-scoped, functional return link. A displayed
 * name is never a substitute for the stable identity, including for homonyms. */
internal fun recoverRef(title: String, scope: String): HubEntityRef? {
    val raw = title.removePrefix("<a href=\"").substringBefore('"')
    if (!raw.startsWith("personalhub://entity/v1/")) return null
    val target = HubDeepLinkContract.parse(Uri.parse(raw)).target as? HubDeepLinkContract.EntityTarget ?: return null
    return target.ref.takeIf { appLink(scope, it) == title }
}

/** Record a create intent privately before POST. Never place tokens, UUIDs or
 * pending labels in the outline. Stop if multiple rows could be the response. */
internal class WorkflowyCreates(
    private val tree: ProjectionTree,
    private val index: WorkflowySyncIndex,
    private val children: (String) -> MutableList<WorkflowyProjectionNode>,
) {
    private val slot = "pending"
    private fun signature(name: String, note: String) = syncHash(titleHash(name) + "\u0000" + note)

    fun resume() {
        val raw = tree.journal.read(slot).orEmpty()
        if (raw.isEmpty()) return
        val body = raw.substringAfter('|')
        check(raw.substringBefore('|') == syncHash(body)) { INVALID_INDEX }
        val fields = body.split('|')
        check(fields.size == 5) { INVALID_INDEX }
        val (key, parent, state, stamp, ids) = fields
        if (index.get(key) == null) {
            val before = ids.split(',').toSet()
            val found = children(parent).filter { it.id !in before && it.mirrorOrigin == null &&
                signature(it.name, it.note) == stamp }
            check(found.size <= 1) { MANUAL_CHANGE }
            if (found.isNotEmpty()) bind(key, parent, state, found.single())
        }
        tree.journal.write(slot, "")
    }

    private fun bind(key: String, parent: String, state: String, node: WorkflowyProjectionNode) {
        check(state in setOf("C", "P", "A")) { INVALID_INDEX }
        index.put(Record(key, node.id, parent, state = state, titleHash = titleHash(node.name)))
    }

    fun create(parent: String, key: String, state: String, name: String, note: String = ""): WorkflowyProjectionNode {
        val siblings = children(parent)
        val stamp = signature(name, note)
        val before = siblings.filter { it.mirrorOrigin == null && signature(it.name, it.note) == stamp }
            .joinToString(",") { it.id }
        val body = listOf(key, parent, state, stamp, before).joinToString("|")
        tree.journal.write(slot, syncHash(body) + "|" + body)
        val node = tree.create(parent, name, note)
        siblings.add(node)
        bind(key, parent, state, node)
        tree.journal.write(slot, "")
        return node
    }
}
