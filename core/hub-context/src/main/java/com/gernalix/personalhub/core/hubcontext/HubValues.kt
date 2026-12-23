package com.gernalix.personalhub.core.hubcontext

import com.gernalix.personalhub.contracts.database.HubEntityRef
import java.util.Locale

/** Scalar values retain their own field and definition. References use the original Hub identity. */
sealed interface HubValueKey {
    data class Field(val kind: String, val scope: String, val value: String) : HubValueKey {
        override fun toString() = "Field($kind)"
    }
    data class Entity(val ref: HubEntityRef) : HubValueKey {
        override fun toString() = "Entity(${ref.moduleId}/${ref.entityKind})"
    }
}

private val spaces = Regex("\\s+")
fun hubValueName(value: String) = value.trim().replace(spaces, " ").lowercase(Locale.ROOT)

/** [field] is a local presentation slot. It never substitutes for the identity of a referenced entity. */
data class HubValue(
    val field: String,
    val label: String,
    val key: HubValueKey = HubValueKey.Field(field, "", hubValueName(label)),
    val personalTag: Boolean = false,
    val captionRes: Int = 0,
) {
    constructor(field: String, label: String, ref: HubEntityRef, personalTag: Boolean = false, captionRes: Int = 0) :
        this(field, label, HubValueKey.Entity(ref), personalTag, captionRes)

    val ref get() = (key as? HubValueKey.Entity)?.ref
    override fun toString() = "HubValue($field)"
}

/** Local, subordinate records can have an owner destination without acquiring a new canonical ID. */
data class HubValueRecord(
    val ref: HubEntityRef,
    val title: String,
    val detail: String? = null,
    val at: Long? = null,
    val destination: HubEntityRef? = ref,
    // Since When and Countdown share the same canonical counter identity, but have distinct screens.
    val groupModule: String = ref.moduleId,
) {
    override fun toString() = "HubValueRecord(${ref.moduleId}/${ref.entityKind})"
}

/** A read-only view over the active profile. No tag creation, inferred relationship or write-back. */
class HubValueIndex internal constructor(
    private val byRecord: Map<HubEntityRef, List<HubValue>>,
    private val rows: Map<HubEntityRef, HubValueRecord>,
    private val byKey: Map<HubValueKey, List<HubValueRecord>>,
    private val localIds: Map<HubEntityRef, HubEntityRef>,
    val incomplete: Boolean,
) {
    fun records(module: String, kind: String) = rows.values.filter { it.ref.moduleId == module && it.ref.entityKind == kind }
    fun canonical(ref: HubEntityRef) = localIds[ref] ?: ref
    fun fields(ref: HubEntityRef) = byRecord[canonical(ref)].orEmpty()
    fun field(ref: HubEntityRef, field: String) = fields(ref).firstOrNull { it.field == field }
    fun matches(key: HubValueKey) = byKey[key].orEmpty()
    fun repeated(value: HubValue?) = value != null && matches(value.key).size >= 2

    companion object {
        val Empty = HubValueIndex(emptyMap(), emptyMap(), emptyMap(), emptyMap(), false)
    }
}

class HubValueBuilder {
    internal val records = linkedMapOf<HubEntityRef, HubValueRecord>()
    private val values = mutableMapOf<HubEntityRef, MutableList<HubValue>>()
    private val matches = mutableMapOf<HubValueKey, LinkedHashSet<HubEntityRef>>()
    private val locals = mutableMapOf<HubEntityRef, HubEntityRef>()
    internal var incomplete = false
    private val requested = linkedSetOf<HubEntityRef>()
    internal val references get() = matches.keys.filterIsInstance<HubValueKey.Entity>().mapTo(requested.toMutableSet()) { it.ref }

    /** Request backlinks for a displayed reference without counting the UI or a mapping as a record. */
    fun request(ref: HubEntityRef) {
        if (ref.canonicalId.isNotBlank()) requested.add(ref)
    }

    fun record(row: HubValueRecord, fields: Iterable<HubValue> = emptyList(), localId: String? = null) {
        if (row.ref.canonicalId.isBlank()) return
        records[row.ref] = row
        if (localId != null) locals[row.ref.copy(canonicalId = localId)] = row.ref
        for (field in fields) add(row.ref, field)
    }

    fun add(ref: HubEntityRef, field: HubValue) {
        if (field.label.isBlank() || field.ref?.canonicalId?.isBlank() == true) return
        val list = values.getOrPut(ref) { mutableListOf() }
        if (list.none { it.field == field.field && it.key == field.key }) list += field
        matches.getOrPut(field.key) { linkedSetOf() }.add(ref)
    }

    /** Backlinks don't manufacture another field on the source record. */
    fun link(target: HubEntityRef, row: HubValueRecord) {
        if (target.canonicalId.isBlank() || row.ref.canonicalId.isBlank() || row.ref == target) return
        records.putIfAbsent(row.ref, row)
        matches.getOrPut(HubValueKey.Entity(target)) { linkedSetOf() }.add(row.ref)
    }

    fun build(): HubValueIndex = HubValueIndex(values, records, matches.mapValues { (_, ids) ->
        ids.mapNotNull(records::get).sortedByDescending { it.at }
    }, locals, incomplete)
}

/** For example, an ETA and a pickup deadline can render identically and still open different lists. */
fun hubField(kind: String, caption: Int, label: String, identity: String = hubValueName(label), scope: String = "") =
    HubValue(kind, label, HubValueKey.Field(kind, scope, identity), captionRes = caption)

/** A generic field is eligible only inside its own definition. Never group personal handles or links. */
fun hubCustomValue(field: String, definitionId: String, title: String, text: String): HubValue? {
    val value = text.trim()
    if (definitionId.isBlank() || value.isBlank() || value.length > 120 || value.any(Char::isISOControl)) return null
    if (identifierTitle.containsMatchIn(title) || identifierValue.containsMatchIn(value)) return null
    return HubValue(field, value, HubValueKey.Field(field, definitionId, hubValueName(value)))
}

private val identifierTitle = Regex(
    """(?i)(?:^|[^\p{L}\d])(?:id|uuid|username|user\s*name|email|e-mail|phone|mobile|telephone|tel|nickname|handle|password|token|url|link|iban|passport|social security|telefono|cellulare|soprannome|codice fiscale)(?:$|[^\p{L}\d])"""
)
private val identifierValue = Regex(
    """(?i)@|://|^www\.|^\+?[\d ()/.-]{7,}$|^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$"""
)
