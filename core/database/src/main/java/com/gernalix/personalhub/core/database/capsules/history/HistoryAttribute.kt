package com.gernalix.personalhub.core.database.capsules.history

/** Single-purpose selectors for History. They use the original journal and its group/page semantics. */
data class HistoryAttribute(
    val property: Kind, val value: String, val source: String, val scope: String = "",
    val column: String = "", val jsonType: String = "",
) {
    enum class Kind { ORIGIN, ACTOR, ENTITY, GROUP, VERSION, STATUS, REVERSIBLE, UNDONE, FIELD, BEFORE, AFTER }

    override fun toString() = "HistoryAttribute($property)"

    internal fun accepts(journal: String) = if (property == Kind.GROUP)
        journal in setOf("semantic","activity","git") else journal == source

    internal fun condition(journal: String, alias: String, args: MutableList<Any?>): String {
        if (!accepts(journal)) return "0"
        val expression = when (property) {
            Kind.ORIGIN -> when (journal) {
                "semantic" -> "$alias.actor_source"
                "git" -> "$alias.source"
                "activity" -> "$alias.origin"
                else -> return "0"
            }
            Kind.ACTOR -> if (journal == "semantic") "$alias.actor_type" else return "0"
            Kind.ENTITY -> when (journal) {
                "semantic" -> "COALESCE($alias.entity_kind,$alias.entity_type)"
                "git" -> "$alias.table_name"
                "activity" -> "$alias.entity_kind"
                else -> return "0"
            }
            Kind.GROUP -> if (journal == "semantic") "$alias.transaction_id" else "$alias.group_id"
            Kind.VERSION -> if (journal == "activity") "CAST($alias.app_version AS TEXT)" else return "0"
            Kind.STATUS -> if (journal == "activity") "$alias.status" else return "0"
            Kind.REVERSIBLE -> if (journal == "activity") "CAST($alias.reversible AS TEXT)" else return "0"
            Kind.UNDONE -> when (journal) {
                "activity" -> "CASE WHEN $alias.status='REVERTED' THEN '1' ELSE '0' END"
                "git" -> "CASE WHEN NULLIF($alias.reverted_by,'') IS NOT NULL THEN '1' ELSE '0' END"
                else -> return "0"
            }
            Kind.FIELD, Kind.BEFORE, Kind.AFTER -> return changedField(journal,alias,args)
        }
        args += value
        return "$expression=?"
    }

    private fun changedField(journal: String, alias: String, args: MutableList<Any?>): String {
        if (!isFieldName(column) || scope.isBlank() || journal !in setOf("semantic","git","activity")) return "0"
        val (kind, before, after) = when (journal) {
            "semantic" -> Triple("$alias.entity_type", "$alias.before_json", "$alias.after_json")
            "activity" -> Triple("$alias.source_table", "$alias.before_payload", "$alias.after_payload")
            else -> Triple("$alias.table_name","$alias.display_before","$alias.display_after")
        }
        args += scope
        // Only simple field names are accepted. Values, types and entity kinds are always bound parameters.
        fun extract(fn: String, side: String) = "$fn(CASE WHEN json_valid($side) THEN $side ELSE '{}' END, '$.$column')"
        val old = extract("json_extract",before)
        val new = extract("json_extract",after)
        val oldType = extract("json_type",before)
        val newType = extract("json_type",after)
        val different = "$kind=? AND ($oldType IS NOT $newType OR $old IS NOT $new)"
        if (property == Kind.FIELD) return different
        val side = if (property == Kind.BEFORE) before else after
        args += jsonType
        args += value
        return "$different AND ${extract("json_type",side)}=? AND CAST(${extract("json_extract",side)} AS TEXT)=?"
    }

    companion object {
        private val name = Regex("[A-Za-z][A-Za-z0-9_]{0,80}")
        fun isFieldName(column: String) = name.matches(column)
    }
}
