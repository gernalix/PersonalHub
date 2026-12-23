package com.gernalix.personalhub.bridge

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import org.json.JSONArray
import org.json.JSONObject

/** Projections are explicit. Private attachments, credentials and technical tables are excluded. */
internal object BridgeRead {
    data class Relation(val field: String, val to: String, val targetField: String)
    data class Entity(
        val key: String,
        val fields: List<String>,
        val search: List<String>,
        val predicate: String = "1",
        val relations: List<Relation> = emptyList(),
        val label: String? = null,
    )

    val entities = mapOf(
        "finance_transactions" to Entity("uuid",
            listOf("uuid", "id", "amount", "currency", "notes", "occurredAt", "updatedAt", "accountId", "titleId",
                "placeId", "fromReceipt", "personId", "recurrenceId", "reminderAt", "chainId", "macroId", "occurrenceKey",
                "person_canonical_id", "createdAt"),
            listOf("notes", "uuid"),
            relations = listOf(Relation("accountId", "finance_accounts", "id"),
                Relation("titleId", "finance_titles", "id"), Relation("placeId", "places", "uuid"),
                Relation("personId", "contacts", "id")),
            label = "(SELECT name FROM finance_titles t WHERE t.id=finance_transactions.titleId)"),
        "finance_line_items" to Entity("uuid", listOf("uuid", "id", "transactionId", "name", "quantity", "unitPrice", "productId"),
            listOf("name"), relations = listOf(Relation("transactionId", "finance_transactions", "id"))),
        "finance_accounts" to Entity("id", listOf("id", "name", "currency", "openedAt", "included"), listOf("name")),
        "finance_titles" to Entity("id", listOf("id", "name"), listOf("name")),
        "contacts" to Entity("public_id", listOf("public_id", "id", "created_at", "updated_at", "archived_at"),
            listOf("public_id"), "deleted_at IS NULL",
            label = "(SELECT value FROM contact_fields f WHERE f.contact_id=contacts.id AND f.field_type='name' ORDER BY f.id LIMIT 1)"),
        "contact_fields" to Entity("id",
            listOf("id", "contact_id", "field_type", "value", "description", "added_at", "edited_at", "custom_definition_id"),
            listOf("field_type", "value"), "field_type<>'photo' AND EXISTS (SELECT 1 FROM contacts c WHERE c.id=contact_id AND c.deleted_at IS NULL)",
            listOf(Relation("contact_id", "contacts", "id"), Relation("custom_definition_id", "contact_custom_field_definitions", "id"))),
        "contact_custom_field_definitions" to Entity("id",
            listOf("id", "owner_contact_id", "title", "kind", "position", "updated_at"),
            listOf("title"), "owner_contact_id IS NULL OR EXISTS (SELECT 1 FROM contacts c WHERE c.id=owner_contact_id AND c.deleted_at IS NULL)",
            listOf(Relation("owner_contact_id", "contacts", "id"))),
        "places" to Entity("uuid", listOf("uuid", "nickname", "address", "lat", "lon", "radius_m", "notes",
            "source_app", "created_at", "updated_at", "archived", "first_check_in_at_place"), listOf("nickname", "address", "notes")),
        "sessions" to Entity("canonical_id", listOf("canonical_id", "id", "title", "start_ms", "end_ms",
            "expected_end_ms", "created_at_ms", "updated_at_ms"), listOf("title"), "deleted_at_ms IS NULL"),
    )

    fun historyHead(db: SupportSQLiteDatabase): Long =
        db.query("SELECT COALESCE(max(sequence),0) FROM ${LocalHistoryStore.TABLE}").use {
            check(it.moveToFirst())
            it.getLong(0)
        }

    fun entity(name: String): Entity = entities[name] ?: throw BridgeFailure("unsupported_entity")

    fun schema(db: SupportSQLiteDatabase): JSONObject = JSONObject().apply {
        entities.forEach { (table, entity) ->
            val columns = JSONObject()
            db.query("PRAGMA table_info(${id(table)})").use { cursor ->
                while (cursor.moveToNext()) {
                    val column = cursor.getString(1)
                    if (column in entity.fields) columns.put(column, cursor.getString(2))
                }
            }
            put(table, JSONObject().put("key", entity.key).put("columns", columns)
                .put("label", entity.label != null).put("relations", JSONArray(entity.relations.map {
                    JSONObject().put("field", it.field).put("entity", it.to).put("column", it.targetField)
                })))
        }
    }

    fun query(db: SupportSQLiteDatabase, request: JSONObject): JSONArray {
        request.fields("cmd", "entity", "q", "field", "equals", "after", "limit")
        val table = request.string("entity")
        val entity = entity(table)
        val args = mutableListOf<Any>()
        val where = mutableListOf("(${entity.predicate})")
        request.optionalString("q")?.let { term ->
            val expressions = entity.search.map(::id) + listOfNotNull(entity.label)
            where += expressions.joinToString(" OR ", "(", ")") { expression ->
                args += term
                "instr(lower(CAST($expression AS TEXT)),lower(?))>0"
            }
        }
        request.optionalString("field")?.let { field ->
            bridgeRequire(field in entity.fields)
            val value = request.opt("equals") ?: throw BridgeFailure("invalid_request")
            when (value) {
                JSONObject.NULL -> where += "${id(field)} IS NULL"
                is Long, is String -> {
                    where += "${id(field)}=?"
                    args += value
                }
                else -> throw BridgeFailure("invalid_request")
            }
        } ?: bridgeRequire(!request.has("equals"))
        request.optionalString("after")?.let {
            where += "${id(entity.key)}>?"
            args += it
        }
        val limit = if (request.has("limit")) request.integer("limit") else 20L
        bridgeRequire(limit in 1..50)
        args += limit
        return select(db, table, entity, where.joinToString(" AND "), args.toTypedArray())
    }

    fun record(db: SupportSQLiteDatabase, table: String, key: String): JSONObject? {
        val entity = entity(table)
        val rows = select(db, table, entity, "(${entity.predicate}) AND ${id(entity.key)}=?", arrayOf<Any>(key, 1))
        return rows.optJSONObject(0)
    }

    private fun select(
        db: SupportSQLiteDatabase, table: String, entity: Entity, where: String, args: Array<out Any>,
    ): JSONArray {
        val columns = entity.fields.joinToString(",", transform = ::id)
        val label = entity.label?.let { ",$it AS bridge_label" }.orEmpty()
        return db.query("SELECT $columns$label FROM ${id(table)} WHERE $where ORDER BY ${id(entity.key)} LIMIT ?", args).use { cursor ->
            JSONArray().apply {
                while (cursor.moveToNext()) {
                    val values = JSONObject()
                    entity.fields.forEachIndexed { index, field -> values.put(field, value(cursor, index)) }
                    if (entity.label != null) values.put("bridge_label", value(cursor, entity.fields.size))
                    put(values.put("revision", BridgeProtocol.sha256(values.toString().toByteArray())))
                }
            }
        }
    }

    fun relations(db: SupportSQLiteDatabase, table: String, record: JSONObject): JSONArray =
        JSONArray(entity(table).relations.mapNotNull { relation ->
            val value = record.opt(relation.field)
            if (value == null || value == JSONObject.NULL) return@mapNotNull null
            val target = entity(relation.to)
            val related = select(db, relation.to, target, "(${target.predicate}) AND ${id(relation.targetField)}=?", arrayOf(value, 1))
            JSONObject().put("field", relation.field).put("entity", relation.to).put("record", related.optJSONObject(0) ?: JSONObject.NULL)
        })

    fun id(name: String) = "`$name`"

    fun value(cursor: Cursor, index: Int): Any = when (cursor.getType(index)) {
        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
        Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
        else -> throw BridgeFailure("unsupported_value")
    }
}
