package com.gernalix.personalhub.core.database.capsules.history

import androidx.sqlite.db.SupportSQLiteDatabase

/** Query-only facade over the canonical journals. No event copies or inferred history. */
object HistoryQueryCapsule {
    data class Operation(val source: String, val value: String)
    data class Filter(
        val modules: Set<String>? = null,
        val fromMs: Long? = null,
        val toMs: Long? = null,
        val query: String = "",
        val entityKind: String? = null,
        val entityId: String? = null,
        val eventId: String? = null,
        val operation: Operation? = null,
        val attribute: HistoryAttribute? = null,
    )
    data class Cursor(val occurredAt: Long, val key: String)
    data class Group(val source: String, val groupId: String, val module: String, val occurredAt: Long, val key: String,
        val entityKind: String? = null, val label: String? = null, val detail: String? = null)
    data class Page(val groups: List<Group>, val next: Cursor?)

    fun page(db: SupportSQLiteDatabase, filter: Filter, before: Cursor? = null, limit: Int = 50): Page {
        require(limit in 1..100)
        if (filter.modules?.isEmpty() == true) return Page(emptyList(), null)
        val args = mutableListOf<Any?>()
        val linkedGroup = filter.eventId?.let { eventId -> db.query(
            "SELECT transaction_id FROM mutation_events WHERE event_id=? UNION ALL SELECT group_id FROM hub_git_history_index WHERE id=? UNION ALL SELECT group_id FROM hub_activity_log WHERE id=? LIMIT 1",
            arrayOf(eventId,eventId,eventId),
        ).use { c -> if(c.moveToFirst() && !c.isNull(0)) c.getString(0) else null } }
        data class Source(val type: String, val table: String, val alias: String, val from: String,
            val module: String, val time: String, val kind: String, val entity: String,
            val id: String, val group: String, val rawGroup: String, val eligible: String)
        fun source(type: String, alias: String): Source {
            val e = "${alias}_entity"
            return when (type) {
                "semantic" -> Source(type, "mutation_events", alias, "mutation_events $alias",
                    "CASE WHEN $alias.module='money' THEN 'soldi' ELSE $alias.module END",
                    "$alias.occurred_at", "COALESCE($alias.entity_kind,$alias.entity_type)",
                    "COALESCE($alias.canonical_id,$alias.entity_id)", "$alias.event_id",
                    "$alias.transaction_id", "$alias.transaction_id", "1")
                "git" -> {
                    val module = moduleCase("$alias.table_name").replace("e.", "$e.")
                    // Canonical lookup is needed only for Since When mode or an entity filter.
                    // Most history rows must never scan all canonical identities of their table.
                    // Restrict the indexed local_table key itself (PR152); a separate AND can
                    // still visit every identity before comparing the encoded row key.
                    val identityTable = if (filter.entityKind != null || filter.entityId != null)
                        "$alias.table_name" else "CASE WHEN $alias.table_name='since_when_counters' THEN $alias.table_name END"
                    Source(type, "hub_git_history_index", alias,
                        "hub_git_history_index $alias LEFT JOIN hub_entities $e ON $e.local_table=$identityTable AND ($alias.row_key=hex(quote($e.local_key)) OR $alias.row_key=hex($e.local_key))",
                        module, "$alias.occurred_at", "$e.entity_kind", "$e.canonical_id", "$alias.id",
                        "COALESCE(NULLIF($alias.group_id,''),$alias.id)", "$alias.group_id",
                        "($alias.group_id IS NULL OR NOT EXISTS (SELECT 1 FROM mutation_events m INDEXED BY index_mutation_events_transaction_id WHERE m.transaction_id=$alias.group_id AND (CASE WHEN m.module='money' THEN 'soldi' ELSE m.module END)=$module)) AND $alias.table_name NOT IN ('hub_context_members','hub_entity_bindings','hub_activity_log','hub_entities','hub_entity_aliases','hub_external_identities','mutation_events')")
                }
                "activity" -> Source(type, "hub_activity_log", alias, "hub_activity_log $alias",
                    "$alias.module_id", "$alias.occurred_at", "$alias.entity_kind", "$alias.entity_id", "$alias.id",
                    "COALESCE(NULLIF($alias.group_id,''),$alias.id)", "$alias.group_id",
                    "$alias.is_system=0 AND ($alias.group_id IS NULL OR NOT EXISTS (SELECT 1 FROM mutation_events m INDEXED BY index_mutation_events_transaction_id WHERE m.transaction_id=$alias.group_id AND (CASE WHEN m.module='money' THEN 'soldi' ELSE m.module END)=$alias.module_id)) AND ($alias.group_id IS NULL OR NOT EXISTS (SELECT 1 FROM hub_git_history_index g WHERE g.group_id=$alias.group_id))")
                else -> Source(type, "hub_git_applied_patches", alias, "hub_git_applied_patches $alias",
                    "'settings'", "$alias.applied_at", "NULL", "NULL", "$alias.id", "$alias.id", "$alias.id", "1")
            }
        }
        fun conditions(s: Source): String {
            val clauses = mutableListOf<String>()
            if (s.type == "git" && filter.eventId == null && filter.modules != null) {
                clauses += gitModuleScope("${s.alias}.table_name", filter.modules)
            }
            clauses += s.eligible
            if (filter.eventId != null) {
                clauses += "(${s.id}=? OR ${s.group}=?)"; args += filter.eventId; args += linkedGroup
            } else {
                filter.modules?.let { values -> clauses += "${s.module} IN (${values.joinToString(",") { "?" }})"; args.addAll(values.sorted()) }
                filter.attribute?.let { attribute ->
                    clauses += "${s.module}<>'wordpulse'"
                    clauses += attribute.condition(s.type, s.alias, args)
                }
                filter.operation?.let { operation ->
                    when (s.type) {
                        "semantic" -> { clauses += "${s.alias}.event_type=?"; args += operation.value }
                        "git" -> { clauses += "${s.alias}.operation=?"; args += operation.value }
                        "activity" -> { clauses += "${s.alias}.action=?"; args += operation.value }
                        "patch" -> if (operation.value != "applied") clauses += "0"
                    }
                }
                filter.fromMs?.let { clauses += "${s.time}>=?"; args += it }
                filter.toMs?.let { clauses += "${s.time}<=?"; args += it }
                filter.entityKind?.let { clauses += "${s.kind}=?"; args += it }
                filter.entityId?.let { clauses += "${s.entity}=?"; args += it }
                if (filter.query.isNotBlank()) {
                    val match = HistorySearchIndex.matchQuery(filter.query)
                    if (match == null) clauses += "0" else {
                        val index = HistorySearchIndex.indexFor(s.table)
                        clauses += "${s.alias}.rowid IN (SELECT docid FROM `$index` WHERE `$index` MATCH ?)"; args += match
                    }
                }
            }
            return clauses.joinToString(" AND ")
        }
        val selected = listOf("semantic", "git", "activity", "patch")
            .filter { filter.operation == null || filter.operation.source == it }
            .filter { filter.attribute == null || filter.attribute.accepts(it) }
        if (selected.isEmpty()) return Page(emptyList(), null)
        val branches = selected.mapIndexed { index, type ->
            val row = source(type, "r$index")
            val where = conditions(row)
            fun latest(sameGroup: String, forcedIndex: String? = null): String {
                val newer = source(type, "n$index")
                val indexedFrom = if (forcedIndex == null) newer.from else newer.from.replace(
                    "${newer.table} ${newer.alias}", "${newer.table} ${newer.alias} INDEXED BY $forcedIndex")
                val newerWhere = conditions(newer)
                return "NOT EXISTS (SELECT 1 FROM $indexedFrom WHERE $sameGroup AND ${newer.module}=${row.module} AND (${newer.time}>${row.time} OR (${newer.time}=${row.time} AND ${newer.id}>${row.id})) AND $newerWhere)"
            }
            // Explicit group lookups avoid SQLite selecting a broad module/time index for the
            // correlated subquery. Split the legacy group/id alternatives into indexed lookups.
            val newer = source(type, "n$index")
            val newest = when (type) {
                "patch" -> "1"
                "semantic" -> latest("${newer.rawGroup}=${row.group}", "index_mutation_events_group_time")
                else -> {
                    val groupIndex = if (type == "git") "index_hub_git_history_group" else "index_hub_activity_log_group_id_occurred_at"
                    latest("${newer.rawGroup}=${row.group}", groupIndex) + " AND " +
                        latest("${newer.id}=${row.group} AND NULLIF(${newer.rawGroup},'') IS NULL")
                }
            }
            val key = if (type == "patch") "'patch:'||${row.group}" else "'$type:'||${row.group}||':'||${row.module}"
            val boundary = if (before != null && filter.eventId == null) {
                args.addAll(listOf(before.occurredAt, before.occurredAt, before.key))
                "AND (${row.time}<? OR (${row.time}=? AND ($key)<?))"
            } else ""
            args += limit + 1
            // Each source contributes at most one page, then the small merged page is sorted.
            val orderedFrom = if (type == "git") row.from.replace("${row.table} ${row.alias}",
                "${row.table} ${row.alias} INDEXED BY index_hub_git_history_time") else row.from
            "SELECT * FROM (SELECT '$type' source,${row.group} group_id,${row.module} module,${row.time} occurred_at,$key page_key FROM $orderedFrom WHERE $where AND $newest $boundary ORDER BY ${row.time} DESC,page_key DESC LIMIT ?)"
        }
        args += limit + 1
        val sql = "WITH candidates AS (${branches.joinToString(" UNION ALL ")}) SELECT source,group_id,module,occurred_at,page_key FROM candidates ORDER BY occurred_at DESC,page_key DESC LIMIT ?"
        val rows = db.query(sql,args.toTypedArray()).use { c -> buildList {
            while (c.moveToNext()) add(Group(c.getString(0),c.getString(1),c.getString(2),c.getLong(3),c.getString(4)))
        } }
        val shown = rows.take(limit)
        return Page(shown, if (rows.size>limit) shown.last().let { Cursor(it.occurredAt,it.key) } else null)
    }

    /** Current temporal records are a separate view, never fabricated mutation events. */
    fun records(db: SupportSQLiteDatabase, filter: Filter, before: Cursor? = null, limit: Int = 50): Page {
        require(limit in 1..100)
        if (filter.modules?.isEmpty() == true || filter.attribute != null) return Page(emptyList(),null)
        val args = mutableListOf<Any?>()
        val match = HistorySearchIndex.matchQuery(filter.query)
        fun search(table: String, rowid: String): String {
            if (filter.query.isBlank()) return "1"
            if (match == null) return "0"
            val index = HistorySearchIndex.indexFor(table)
            args += match
            return "$rowid IN (SELECT docid FROM `$index` WHERE `$index` MATCH ?)"
        }
        val sources = mutableListOf<String>()
        fun source(table: String, alias: String, local: String, canonical: String, time: String,
            module: String, kind: String, label: String, detail: String = "NULL", joins: String = "",
            predicate: String = "1", scale: Long = 1, ownTextSearch: Boolean = false,
            searchCondition: () -> String) {
            val modules = if (table == "since_when_counters") setOf("since_when", "countdown") else setOf(module)
            if (filter.modules != null && filter.modules.intersect(modules).isEmpty()) return
            if (filter.entityKind != null && filter.entityKind != kind) return
            val clauses = mutableListOf(predicate, "e.lifecycle='ACTIVE'", "e.entity_kind='$kind'",
                "e.local_table='$table'", "e.local_key=CAST($local AS TEXT)")
            val moduleSql = if (table == "since_when_counters") "CASE WHEN $alias.mode='COUNTDOWN' THEN 'countdown' ELSE 'since_when' END" else "'$module'"
            if (table == "since_when_counters" && filter.modules != null) {
                val selected = filter.modules.intersect(modules).sorted()
                clauses += "$moduleSql IN (${selected.joinToString(",") { "?" }})"; args.addAll(selected)
            }
            filter.fromMs?.let {
                clauses += "$time>=?"; args += Math.floorDiv(it, scale) + if (Math.floorMod(it, scale) == 0L) 0 else 1
            }
            filter.toMs?.let { clauses += "$time<=?"; args += Math.floorDiv(it, scale) }
            filter.entityId?.let { clauses += "$canonical=?"; args += it }
            if (before != null) {
                val at = Math.floorDiv(before.occurredAt, scale)
                if (Math.floorMod(before.occurredAt, scale) != 0L) {
                    clauses += "$time<=?"; args += at
                } else {
                    clauses += "($time<? OR ($time=? AND $canonical<?))"
                    args.addAll(listOf(at, at, before.key))
                }
            }
            clauses += searchCondition()
            // Ordered owner reads stop at limit+1. Own-field FTS may instead seek a rare old match by rowid.
            val orderedIndex = if (filter.entityId == null && (filter.query.isBlank() || !ownTextSearch)) " INDEXED BY index_hub_history_records_$table" else ""
            val occurred = if (scale == 1L) time else "$time*$scale"
            args += limit + 1
            sources += "SELECT * FROM (SELECT $canonical canonical_id,$moduleSql module_id,$occurred occurred_at," +
                "'$kind' entity_kind,$label label,$detail detail FROM $table $alias$orderedIndex " +
                "CROSS JOIN hub_entities e ON e.canonical_id=$canonical $joins WHERE ${clauses.joinToString(" AND ")} " +
                "ORDER BY $time DESC,$canonical DESC LIMIT ?)"
        }
        source("intake_events", "i", "i.id", "i.canonical_id", "i.timestamp_utc", "substances", "substances/intake",
            "s.name", "CAST(i.dose AS TEXT)||' '||i.dose_unit", "CROSS JOIN substances s ON s.id=i.substance_id") { search("substances", "s.rowid") }
        source("prescriptions", "p", "p.id", "p.canonical_id", "p.prescription_epoch_day", "substances", "substances/prescription",
            "s.name", joins = "CROSS JOIN substances s ON s.id=p.substance_id", scale = 86_400_000) { search("substances", "s.rowid") }
        source("sessions", "s", "s.id", "s.canonical_id", "s.start_ms", "timer", "timer/session", "s.title",
            predicate = "s.deleted_at_ms IS NULL", ownTextSearch = true) { search("sessions", "s.rowid") }
        source("contacts", "c", "c.id", "c.public_id", "c.created_at", "people", "people/person",
            "(SELECT value FROM contact_fields f WHERE f.contact_id=c.id AND f.field_type='name' ORDER BY is_primary DESC,position,id LIMIT 1)",
            predicate = "c.deleted_at IS NULL") {
            if (filter.query.isBlank()) "1" else "EXISTS(SELECT 1 FROM contact_fields f WHERE f.contact_id=c.id AND ${search("contact_fields", "f.rowid")})"
        }
        source("finance_transactions", "t", "t.id", "t.uuid", "t.occurredAt", "soldi", "soldi/transaction",
            "COALESCE(NULLIF(n.name,''),NULLIF(t.notes,''),CAST(t.amount AS TEXT)||' '||t.currency)",
            "CAST(t.amount AS TEXT)||' '||t.currency", "LEFT JOIN finance_titles n ON n.id=t.titleId") {
            if (filter.query.isBlank()) "1" else "(EXISTS (SELECT 1 FROM finance_line_items li WHERE li.transactionId=t.id AND ${search("finance_line_items", "li.rowid")}) OR ${search("finance_titles", "n.rowid")} OR ${search("finance_transactions", "t.rowid")})"
        }
        source("places", "p", "p.uuid", "p.uuid", "p.created_at", "places", "places/place", "p.nickname", "p.address", ownTextSearch = true) { search("places", "p.rowid") }
        source("place_events", "v", "v.id", "v.event_uuid", "v.timestamp", "places", "places/event", "p.nickname", "v.event_type",
            "CROSS JOIN places p ON p.uuid=v.place_id") { search("places", "p.rowid") }
        source("since_when_counters", "s", "s.id", "s.canonical_id", "s.initial_timestamp", "since_when", "since_when/counter",
            "s.title", "s.description", ownTextSearch = true) { search("since_when_counters", "s.rowid") }
        source("wordpulse_sessions", "w", "w.id", "w.id", "w.started_at_utc_ms", "wordpulse", "wordpulse/word_session", "NULL") {
            if (filter.query.isBlank()) "1" else {
                args += filter.query.lowercase(java.util.Locale.ROOT)
                "instr(lower('Typing session WordPulse'),?)>0"
            }
        }
        if (sources.isEmpty()) return Page(emptyList(), null)
        args += limit + 1
        val sql = "WITH records AS (${sources.joinToString(" UNION ALL ")}) " +
            "SELECT canonical_id,module_id,occurred_at,entity_kind,label,detail FROM records " +
            "ORDER BY occurred_at DESC,canonical_id DESC LIMIT ?"
        val rows = db.query(sql,args.toTypedArray()).use { c -> buildList {
            while(c.moveToNext()) add(Group("record",c.getString(0),c.getString(1),c.getLong(2),c.getString(0),
                c.getString(3),c.getString(4),if(c.isNull(5)) null else c.getString(5)))
        } }
        val shown = rows.take(limit)
        return Page(shown,if(rows.size>limit) shown.last().let { Cursor(it.occurredAt,it.key) } else null)
    }

    /** Reject other modules before canonical joins/correlated checks, including empty scopes. */
    private fun gitModuleScope(column: String, modules: Set<String>): String {
        if ("hub" in modules) return "1"
        val tables = GIT_PEOPLE_TABLES + GIT_PLACES_TABLES + GIT_SUBSTANCES_TABLES +
            GIT_WORDPULSE_TABLES + GIT_TIMER_TABLES + GIT_TAG_TABLES
        val clauses = mutableListOf<String>()
        val named = tables.filter { moduleForTable(it) in modules }
        if (named.isNotEmpty()) clauses += "$column IN (${named.joinToString(",") { "'$it'" }})"
        if ("soldi" in modules) clauses += "$column LIKE 'finance_%'"
        if ("salute" in modules) clauses += "$column LIKE 'health_%'"
        if ("since_when" in modules || "countdown" in modules) clauses += "$column='since_when_counters'"
        return if (clauses.isEmpty()) "0" else "(" + clauses.joinToString(" OR ") + ")"
    }

    private fun moduleCase(column: String): String {
        val tables = GIT_PEOPLE_TABLES + GIT_PLACES_TABLES + GIT_SUBSTANCES_TABLES + GIT_WORDPULSE_TABLES + GIT_TIMER_TABLES + GIT_TAG_TABLES
        return "CASE WHEN $column LIKE 'finance_%' THEN 'soldi' WHEN $column LIKE 'health_%' THEN 'salute' " +
            "WHEN $column='since_when_counters' THEN COALESCE(" +
            "(SELECT CASE WHEN c.mode='COUNTDOWN' THEN 'countdown' ELSE 'since_when' END FROM since_when_counters c WHERE c.canonical_id=e.canonical_id)," +
            "(SELECT m.module FROM mutation_events m WHERE m.canonical_id=e.canonical_id AND m.entity_kind='since_when/counter' ORDER BY m.occurred_at DESC,m.sequence DESC LIMIT 1),'since_when') " +
            tables.joinToString(" ") { "WHEN $column='$it' THEN '${moduleForTable(it)}'" } + " ELSE 'hub' END"
    }

private val GIT_PEOPLE_TABLES = setOf(
    "contacts", "contact_fields", "contact_custom_field_definitions", "contact_events", "contact_initiatives", "contact_messaging_links",
    "saved_searches", "saved_search_tags", "tags", "contact_tags", "people_photos",
)

private val GIT_PLACES_TABLES = setOf(
    "places", "place_aliases", "place_links", "place_events", "check_in_attempts",
    "check_in_attempt_candidates", "place_geofence_configs", "place_geofence_transition_log",
    "place_tags", "place_tag_cross_ref", "alert_rules", "alert_place_tag_targets",
    "history_audit_log", "history_actions", "global_stats_state", "route_distance_cache",
)

private val GIT_SUBSTANCES_TABLES = setOf(
    "substances", "intake_events", "stock_adjustments", "prescriptions", "interaction_rules",
    "interaction_targets", "settings", "macros", "macro_items", "notification_state",
)

private val GIT_WORDPULSE_TABLES = setOf(
    "app_state", "correction_events", "word_entries", "wordpulse_sessions", "pvt_results",
)

private val GIT_TIMER_TABLES = setOf(
    "sessions", "session_tags", "quick_event_entries", "quick_event_entry_field_values",
    "quick_event_entry_tags", "quick_event_macro_actions", "quick_event_macro_tags",
    "quick_event_macros", "quick_event_template_fields", "quick_event_template_tags",
    "quick_event_templates", "audit_events", "integrity_stats", "snapshot", "snapshot_history",
    "snapshot_payloads", "ui_prefs_mirror",
)

private val GIT_TAG_TABLES = setOf(
    "hub_tags", "hub_tag_aliases", "hub_tag_assignments", "hub_tag_parents", "hub_saved_tag_filters",
)

fun moduleForTable(table: String): String = when {
    table.startsWith("finance_") -> "soldi"
    table in GIT_PEOPLE_TABLES -> "people"
    table in GIT_PLACES_TABLES -> "places"
    table in GIT_SUBSTANCES_TABLES -> "substances"
    table in GIT_WORDPULSE_TABLES -> "wordpulse"
    table in GIT_TIMER_TABLES -> "timer"
    table in GIT_TAG_TABLES -> "tags"
    table == "since_when_counters" -> "since_when"
    table.startsWith("health_") -> "salute"
    else -> "hub"
}

}
