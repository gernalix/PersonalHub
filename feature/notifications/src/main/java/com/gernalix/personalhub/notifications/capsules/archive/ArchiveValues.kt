package com.gernalix.personalhub.notifications.capsules.archive

import android.content.Context
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.HubValue
import com.gernalix.personalhub.core.hubcontext.HubValueBuilder
import com.gernalix.personalhub.core.hubcontext.HubValueRecord
import java.time.Instant

/** A typed archive selection. No title, sender name or channel label is an identity. */
internal data class ArchiveLink(
    val label: String, val app: String = "", val thread: String = "", val sender: String = "",
    val events: Boolean = false, val channel: String = "", val user: String = "", val phrase: String = "",
    val field: ArchiveProperty? = null, val match: String = "",
) {
    override fun toString() = "ArchiveLink"
}

internal fun ArchiveEvent.channelLink(): ArchiveLink? {
    val channel = snapshot.value("channel")
    val name = snapshot.value("channelName").ifBlank { channel }.trim()
    if (channel.isBlank() || name.length !in 2..80 || name.none(Char::isLetter) ||
        name.any(Char::isISOControl) || (name == channel && !readableChannel.matches(name))) return null
    return ArchiveLink(name, snapshot.value("package"), events = true, channel = channel, user = snapshot.value("user"))
}

private val readableChannel = Regex("""[\p{L}][\p{L} '-]{1,60}""")

/** Two distinct rows are sufficient. All lookups run on the archive reader, outside composition. */
internal fun ArchiveStore.repeated(links: Set<ArchiveLink>): Set<ArchiveLink> {
    if (links.isEmpty()) return emptySet()
    return links.filterTo(mutableSetOf()) { link ->
        if (link.field?.messageColumn != null) return@filterTo read { db ->
            val column = requireNotNull(link.field.messageColumn)
            val group = if (link.field in setOf(ArchiveProperty.THREAD_TYPE, ArchiveProperty.THREAD_QUALITY))
                " GROUP BY c.id" else ""
            db.rawQuery("""SELECT 1 FROM messages m JOIN identities i ON i.id=m.identity
                JOIN conversations c ON c.id=m.conversation WHERE $column=?$group LIMIT 1 OFFSET 1""",
                arrayOf(link.match)).use { it.moveToFirst() }
        }
        if (link.events && link.field == ArchiveProperty.KIND) return@filterTo read { db ->
            db.rawQuery("SELECT 1 FROM events WHERE kind=? LIMIT 1 OFFSET 1", arrayOf(link.match)).use { it.moveToFirst() }
        }
        if (link.channel.isNotBlank() || link.field != null) return@filterTo relatedEvents(link, null, 2).rows.size == 2
        val (select, key) = when {
            link.events -> "FROM events WHERE package=?" to link.app
            link.thread.isNotBlank() -> "FROM messages WHERE conversation=?" to link.thread
            link.sender.isNotBlank() -> "FROM messages m JOIN identities i ON i.id=m.identity WHERE i.reliable=1 AND m.identity=?" to link.sender
            else -> "FROM conversations c JOIN messages m ON m.conversation=c.id WHERE c.app=?" to link.app
        }
        key.isNotBlank() && read { db ->
            db.rawQuery("SELECT 1 $select LIMIT 1 OFFSET 1", arrayOf(key)).use { it.moveToFirst() }
        }
    }
}

/** Reuse the archive's time/id cursor. Legacy Android SQLite builds don't all expose JSON functions. */
internal fun ArchiveStore.relatedEvents(link: ArchiveLink, before: Long?, size: Int = 100): ArchiveQueryPage<ArchiveEvent, Long> {
    if (link.channel.isEmpty() && link.field == null) return queryPage("", link.app, "", "", before)
    val rows = mutableListOf<ArchiveEvent>()
    var cursor = before
    do {
        val page = queryPage("", link.app, "", "", cursor)
        for (row in page.rows) {
            if (row.matchesEvent(link)) {
                if (rows.size == size) return ArchiveQueryPage(rows, rows.last().id)
                rows += row
            }
        }
        cursor = page.next
    } while (cursor != null)
    return ArchiveQueryPage(rows, null)
}

internal fun ArchiveStore.sourceEvent(message: Long) = read { db ->
    db.rawQuery("SELECT event FROM message_sources WHERE message=? ORDER BY event DESC LIMIT 1",
        arrayOf(message.toString())).use { if (it.moveToFirst()) it.getLong(0) else null }
}

internal suspend fun ArchiveStore.mappedPeople(context: Context, profile: String): Map<Pair<String,String>, List<HubValue>> {
    val mappings = read { db ->
        db.rawQuery("SELECT target_kind,target,person FROM people_mappings WHERE profile=?", arrayOf(profile)).use { c ->
            buildList { while (c.moveToNext()) add((c.getString(0) to c.getString(1)) to c.getString(2)) }
        }
    }
    val dao = com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context).contactsDao()
    val labels = mappings.map { it.second }.distinct().chunked(400).flatMap { dao.getContactsByPublicIds(it) }
        .filter { it.contact.deletedAt == null }.associate { row ->
            val names = row.fields.filter { it.customDefinitionId == null && it.value.isNotBlank() }
            val label = listOf("name", "nickname").firstNotNullOfOrNull { type ->
                names.firstOrNull { it.fieldType == type }?.value
            } ?: context.getString(com.gernalix.personalhub.notifications.R.string.unnamed_person)
            row.contact.publicId to label
        }
    return mappings.mapNotNull { (target, id) ->
        labels[id]?.let { target to HubValue("contact", it, HubEntityRef("people", "person", id)) }
    }.groupBy({ it.first }, { it.second })
}

internal fun ArchiveStore.linkedMessages(profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder) {
    val people = targets.asSequence().filter { it.moduleId == "people" && it.entityKind == "person" }
        .map { it.canonicalId }.toSet()
    if (people.isEmpty()) return
    read { db ->
        // The same message can be linked both by identity and by thread. Deduplicate by message ID.
        db.rawQuery("""
            SELECT p.person,m.id,c.app,m.time FROM people_mappings p
            JOIN messages m ON p.target=m.identity JOIN conversations c ON m.conversation=c.id
            WHERE p.profile=? AND p.target_kind='identity'
            UNION ALL
            SELECT p.person,m.id,c.app,m.time FROM people_mappings p
            JOIN messages m ON p.target=m.conversation JOIN conversations c ON m.conversation=c.id
            WHERE p.profile=? AND p.target_kind='conversation'
        """.trimIndent(), arrayOf(profile, profile)).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) !in people) continue
                index.link(HubEntityRef("people", "person", c.getString(0)),
                    HubValueRecord(HubEntityRef("notifications", "message", c.getString(1)), c.getString(2),
                        at = Instant.parse(c.getString(3)).toEpochMilli()))
            }
        }
    }
}
