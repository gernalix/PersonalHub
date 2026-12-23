package com.gernalix.personalhub.notifications.capsules.archive

private const val CONVERSATION_PAGE_SIZE = 100

/** All associations belong exclusively to the private archive, never to Git-versioned People rows. */
internal class ConversationsStore(private val archive: ArchiveStore) {
    fun conversations(limit: Int=100, after: ConversationRow?=null, app: String=""): List<ConversationRow> =
        queryConversations(limit.coerceIn(1, CONVERSATION_PAGE_SIZE), after, app)

    fun conversationPage(after: ConversationRow?, app: String): ArchiveQueryPage<ConversationRow, ConversationRow> =
        queryConversations(CONVERSATION_PAGE_SIZE + 1, after, app).toPage()

    private fun queryConversations(limit: Int, after: ConversationRow?, app: String): List<ConversationRow> = archive.read { db -> db.rawQuery("SELECT id,app,title,uncertain,is_group FROM conversations WHERE (?='' OR app=?) AND (app>? OR (app=? AND (title>? OR (title=? AND id>?)))) ORDER BY app,title,id LIMIT ?",arrayOf(app,app,after?.app.orEmpty(),after?.app.orEmpty(),after?.title.orEmpty(),after?.title.orEmpty(),after?.id.orEmpty(),limit.toString())).use { c ->
        buildList { while(c.moveToNext())add(ConversationRow(c.getString(0),c.getString(1),c.getString(2),c.getInt(3)!=0,c.getInt(4)!=0)) }
    } }
    fun conversation(id: String): ConversationRow? = archive.read { db -> db.rawQuery("SELECT id,app,title,uncertain,is_group FROM conversations WHERE id=?",arrayOf(id)).use { c -> if(c.moveToFirst())ConversationRow(c.getString(0),c.getString(1),c.getString(2),c.getInt(3)!=0,c.getInt(4)!=0)else null } }
    fun apps(): List<String> = archive.read { db -> db.rawQuery("SELECT DISTINCT app FROM conversations ORDER BY app",null).use { c -> buildList { while(c.moveToNext())add(c.getString(0)) } } }
    fun identities(conversation: String): List<IdentityRow> = archive.read { db -> db.rawQuery("SELECT DISTINCT i.id,i.name,i.reliable FROM identities i JOIN messages m ON m.identity=i.id WHERE m.conversation=?",arrayOf(conversation)).use { c ->
        buildList { while(c.moveToNext())add(IdentityRow(c.getString(0),c.getString(1),c.getInt(2)!=0)) }
    } }
    fun sources(message: Long, limit: Int=100): List<SourceRow> = archive.read { db -> db.rawQuery("SELECT event,slot,historic FROM message_sources WHERE message=? ORDER BY event DESC,slot LIMIT ?",arrayOf(message.toString(),limit.coerceIn(1,100).toString())).use { c -> buildList { while(c.moveToNext())add(SourceRow(c.getLong(0),c.getInt(1),c.getInt(2)!=0)) } } }
    fun map(profile: String, person: String, kind: String, target: String, enabled: Boolean) = synchronized(archive) {
        require(profile.isNotBlank() && person.isNotBlank() && kind in setOf("conversation","identity"))
        val table = if(kind=="conversation") "conversations" else "identities"
        check(archive.readableDatabase.rawQuery("SELECT 1 FROM $table WHERE id=?",arrayOf(target)).use { it.moveToFirst() })
        val args = arrayOf(profile, person, kind, target)
        val db = archive.writableDatabase
        val changed = if (enabled) {
            db.compileStatement("INSERT OR IGNORE INTO people_mappings VALUES(?,?,?,?)").use { statement ->
                args.forEachIndexed { index, value -> statement.bindString(index + 1, value) }
                statement.executeInsert() != -1L
            }
        } else {
            db.delete("people_mappings", "profile=? AND person=? AND target_kind=? AND target=?", args) > 0
        }
        if (changed) {
            ArchiveStore.invalidateConversations()
            archive.requestBackup()
        }
    }
    fun linked(profile: String, kind: String, target: String): List<String> = archive.read { db -> db.rawQuery("SELECT person FROM people_mappings WHERE profile=? AND target_kind=? AND target=?",arrayOf(profile,kind,target)).use { c -> buildList { while(c.moveToNext())add(c.getString(0)) } } }
    fun messages(conversation: String="", person: String="", profile: String="", app: String="", search: String="", from: String="", until: String="", limit: Int=100, before: MessageRow?=null): List<MessageRow> =
        queryMessages(conversation, person, profile, app, search, from, until, limit.coerceIn(1, CONVERSATION_PAGE_SIZE), before)

    fun messagePage(conversation: String, person: String, profile: String, app: String, search: String, from: String, until: String, before: MessageRow?): ArchiveQueryPage<MessageRow, MessageRow> =
        queryMessages(conversation, person, profile, app, search, from, until, CONVERSATION_PAGE_SIZE + 1, before).toPage()

    fun relatedPage(link: ArchiveLink, before: MessageRow?): ArchiveQueryPage<MessageRow, MessageRow> =
        queryMessages(link.thread, "", "", link.app, "", "", "", CONVERSATION_PAGE_SIZE + 1, before, link.sender, link).toPage()

    private fun queryMessages(conversation: String, person: String, profile: String, app: String, search: String, from: String, until: String, limit: Int, before: MessageRow?, sender: String = "", selected: ArchiveLink? = null): List<MessageRow> {
        val clauses=mutableListOf("1=1");val args=mutableListOf<String>()
        if(conversation.isNotBlank()){clauses+="m.conversation=?";args+=conversation}
        selected?.field?.messageColumn?.let { column ->
            clauses += "$column=?"
            args += selected.match
        }
        if (sender.isNotBlank()) { clauses += "m.identity=? AND i.reliable=1"; args += sender }
        if(person.isNotBlank()) { clauses+="EXISTS(SELECT 1 FROM people_mappings p WHERE p.profile=? AND p.person=? AND ((p.target_kind='conversation' AND p.target=m.conversation) OR (p.target_kind='identity' AND p.target=m.identity)))";args+=profile;args+=person }
        if(app.isNotBlank()){clauses+="c.app=?";args+=app}
        if(from.isNotBlank()){clauses+="m.time>=?";args+=utc(from)}
        if(until.isNotBlank()){clauses+="m.time<?";args+=utc(until)}
        val match = archivePrefixMatch(search) ?: return emptyList()
        if (match.isNotEmpty()) {
            clauses += "m.id IN (SELECT docid FROM message_search WHERE content MATCH ?)"
            args += match
        }
        if(before!=null) { clauses+="(m.time<? OR (m.time=? AND m.id<?))";args+=listOf(before.time,before.time,before.id.toString()) }
        args+=limit.toString()
        return archive.read { db -> db.rawQuery("SELECT m.id,m.conversation,m.identity,i.name,m.text,m.time,m.confidence,m.partial,m.revision_of,c.app,c.title,i.reliable FROM messages m JOIN conversations c ON c.id=m.conversation JOIN identities i ON i.id=m.identity WHERE ${clauses.joinToString(" AND ")} ORDER BY m.time DESC,m.id DESC LIMIT ?",args.toTypedArray()).use { c ->
            buildList { while(c.moveToNext())add(MessageRow(c.getLong(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4),c.getString(5),c.getString(6),c.getInt(7)!=0,if(c.isNull(8))null else c.getLong(8),c.getString(9),c.getString(10),c.getInt(11)==1)) }
        } }
    }

    private fun <Row> List<Row>.toPage(): ArchiveQueryPage<Row, Row> =
        if (size > CONVERSATION_PAGE_SIZE) {
            val visible = take(CONVERSATION_PAGE_SIZE)
            ArchiveQueryPage(visible, visible.last())
        } else ArchiveQueryPage(this, null)
}
