package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import androidx.room.withTransaction
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.text.Normalizer
import java.util.UUID
import kotlinx.coroutines.flow.Flow

enum class HubTagMatchMode { AND, OR }

data class HubTagFilter(
    val include: Set<String> = emptySet(),
    val exclude: Set<String> = emptySet(),
    val mode: HubTagMatchMode = HubTagMatchMode.AND,
    val noTags: Boolean = false,
)

enum class HubTagEditResult { Saved, Missing, Changed, Duplicate, Invalid, Failed }

data class HubTagCreateResult(
    val tag: HubTagEntity?,
    val exactDuplicate: HubTagEntity? = null,
    val nearDuplicates: List<HubTagEntity> = emptyList(),
)

data class HubFacetSuggestion(
    val summary: HubEntitySummary,
    val typeLabel: String,
    val icon: String,
    val isTag: Boolean,
)

data class HubFacetSearchPage(
    val results: List<HubFacetSuggestion>,
    val incomplete: Boolean,
)

class SharedTagEngine(
    private val db: PersonalHubDatabase,
) {
    private val dao get() = db.hubTagDao()

    suspend fun search(namespace: String, query: String, limit: Int = 50): List<HubTagEntity> {
        requireNamespace(namespace)
        val normalized = normalize(query.removePrefix("#"))
        val pattern = buildString(normalized.length + 2) {
            append('%')
            for (character in normalized) {
                if (character == '%' || character == '_' || character == '\\') append('\\')
                append(character)
            }
            append('%')
        }
        return dao.search(namespace, pattern, limit)
    }

    fun observe(namespace: String): Flow<List<HubTagEntity>> {
        requireNamespace(namespace)
        return dao.observe(namespace)
    }

    fun observeAssignments(namespace: String): Flow<List<HubTagAssignmentView>> {
        requireNamespace(namespace)
        return dao.observeAssignments(namespace)
    }

    fun observeFilters(namespace: String): Flow<List<HubSavedTagFilter>> {
        requireNamespace(namespace)
        return dao.observeFilters(namespace)
    }

    suspend fun all(): List<HubTagEntity> = dao.allTags()
    suspend fun tagForEdit(id: String): HubTagEntity? = dao.tag(id)

    /** One edit intention: retain identities/edges and update only editable metadata atomically. */
    suspend fun editTag(original: HubTagEntity, name: String, description: String?, icon: String?, color: String?): HubTagEditResult = db.withTransaction {
        val current = dao.tag(original.id) ?: return@withTransaction HubTagEditResult.Missing
        if (current.name != original.name || current.normalizedName != original.normalizedName ||
            current.description != original.description || current.icon != original.icon || current.color != original.color ||
            current.namespace != original.namespace || current.kind != original.kind) return@withTransaction HubTagEditResult.Changed
        val normalized = if (name == current.name) current.normalizedName else normalize(name)
        if (normalized.isEmpty()) return@withTransaction HubTagEditResult.Invalid
        val collision = dao.tag(current.namespace, normalized)
        if (collision != null && collision.id != current.id) return@withTransaction HubTagEditResult.Duplicate
        fun clean(value: String?) = value?.trim()?.takeIf(String::isNotEmpty)
        fun edited(value: String?, stored: String?) = if (value == stored.orEmpty()) stored else clean(value)
        val updated = current.copy(name = if (name == current.name) current.name else name.trim(), normalizedName = normalized,
            description = edited(description, current.description), icon = edited(icon, current.icon), color = edited(color, current.color))
        if (updated != current) dao.upsert(updated.copy(updatedAt = System.currentTimeMillis()))
        HubTagEditResult.Saved
    }
    suspend fun aliases(tagId: String): List<HubTagAlias> = dao.aliases(tagId)
    suspend fun removeAlias(tagId: String, alias: String): Boolean =
        dao.removeAlias(tagId, normalize(alias)) == 1

    suspend fun updateDetails(
        tagId: String,
        description: String?,
        icon: String?,
        color: String?,
    ) {
        val current = requireNotNull(dao.tag(tagId))
        dao.upsert(
            current.copy(
                description = description?.trim()?.takeIf(String::isNotEmpty),
                icon = icon?.trim()?.takeIf(String::isNotEmpty),
                color = color?.trim()?.takeIf(String::isNotEmpty),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun saveFilter(value: HubSavedTagFilter) = dao.saveFilter(value)
    suspend fun deleteFilter(id: String): Boolean = dao.deleteFilter(id) == 1

    suspend fun create(
        namespace: String,
        name: String,
        description: String? = null,
        icon: String? = null,
        color: String? = null,
        kind: String = HubTagKinds.FREE,
        global: Boolean = namespace == HubTagNamespaces.GLOBAL,
        acceptNearDuplicate: Boolean = false,
    ): HubTagCreateResult {
        requireNamespace(namespace)
        require(kind in HubTagKinds.values)
        require((kind == HubTagKinds.CATEGORY) == (namespace == HubTagNamespaces.SOLDI_CATEGORY))
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Tag name is blank" }
        val normalized = normalize(trimmed)
        dao.tag(namespace, normalized)?.let { return HubTagCreateResult(null, exactDuplicate = it) }
        val near = dao.search(namespace, "%", 500).filter { candidate ->
            candidate.normalizedName != normalized && levenshtein(candidate.normalizedName, normalized) <= nearDuplicateDistance(normalized)
        }
        if (near.isNotEmpty() && !acceptNearDuplicate) return HubTagCreateResult(null, nearDuplicates = near)
        val now = System.currentTimeMillis()
        val tag = HubTagEntity(UUID.randomUUID().toString(), namespace, kind, trimmed, normalized, description, icon, color, now, now, isGlobal = global)
        dao.upsert(tag)
        return HubTagCreateResult(tag)
    }

    suspend fun getOrCreate(namespace: String, name: String): HubTagEntity {
        val normalized = normalize(name)
        dao.tag(namespace, normalized)?.let { return it }
        return requireNotNull(create(namespace, name, acceptNearDuplicate = true).tag)
    }

    suspend fun createStable(
        id: String,
        namespace: String,
        name: String,
        metadataJson: String? = null,
        kind: String = HubTagKinds.FREE,
    ): HubTagEntity {
        requireNamespace(namespace)
        require(kind in HubTagKinds.values)
        require(id.isNotBlank())
        dao.tag(id)?.let {
            require(it.namespace == namespace) { "Stable tag id belongs to ${it.namespace}" }
            return it
        }
        val trimmed = name.trim()
        val normalized = normalize(trimmed)
        require(trimmed.isNotEmpty())
        dao.tag(namespace, normalized)?.let { return it }
        val now = System.currentTimeMillis()
        return HubTagEntity(
            id = id,
            namespace = namespace,
            kind = kind,
            name = trimmed,
            normalizedName = normalized,
            createdAt = now,
            updatedAt = now,
            isGlobal = namespace == HubTagNamespaces.GLOBAL,
            metadataJson = metadataJson,
        ).also { dao.upsert(it) }
    }

    suspend fun syncProjection(
        id: String,
        namespace: String,
        name: String,
        archived: Boolean,
        metadataJson: String? = null,
    ): HubTagEntity = db.withTransaction {
        val current = createStable(id, namespace, name, metadataJson)
        require(current.id == id) { "Projection id collision in $namespace" }
        val trimmed = name.trim()
        val normalized = normalize(trimmed)
        if (
            current.name == trimmed &&
            current.normalizedName == normalized &&
            current.archived == archived &&
            current.metadataJson == metadataJson
        ) return@withTransaction current
        val updated = current.copy(
            name = trimmed,
            normalizedName = normalized,
            archived = archived,
            metadataJson = metadataJson,
            updatedAt = System.currentTimeMillis(),
        )
        dao.upsert(updated)
        updated
    }

    suspend fun replaceByNames(target: HubEntityRef, namespace: String, names: Collection<String>) {
        requireNamespace(namespace)
        val desiredNames = names.asSequence().map(String::trim).filter(String::isNotEmpty).distinctBy(::normalize).toList()
        val desired = buildList { for (name in desiredNames) add(getOrCreate(namespace, name)) }
        val current = tags(target).filter { it.namespace == namespace }
        val currentIds = current.mapTo(mutableSetOf(), HubTagEntity::id)
        val desiredIds = desired.mapTo(mutableSetOf(), HubTagEntity::id)
        remove(target, currentIds - desiredIds)
        assign(target, desiredIds - currentIds)
    }

    suspend fun replace(target: HubEntityRef, namespace: String, tagIds: Collection<String>) {
        requireNamespace(namespace)
        val desired = tagIds.distinct().map { id -> requireNotNull(dao.tag(id)) { "Unknown tag: $id" } }
        desired.forEach { require(it.namespace == namespace || it.isGlobal) }
        val current = tags(target).filter { it.namespace == namespace || it.isGlobal }
        val currentIds = current.mapTo(mutableSetOf(), HubTagEntity::id)
        val desiredIds = desired.mapTo(mutableSetOf(), HubTagEntity::id)
        remove(target, currentIds - desiredIds)
        assign(target, desiredIds - currentIds)
    }

    suspend fun assign(
        target: HubEntityRef,
        tagIds: Collection<String>,
        provenance: String = HubTagProvenance.MANUAL,
        assignedAt: Long = System.currentTimeMillis(),
    ) {
        require(provenance in HubTagProvenance.values)
        if (tagIds.isEmpty()) return
        db.withTransaction {
            val binding = ensureBinding(target, assignedAt)
            val tags = tagIds.distinct().map { id -> requireNotNull(dao.tag(id)) { "Unknown tag: $id" } }
            tags.forEach { requireCompatible(target, it) }
            val categoryIds = (dao.tagsForBinding(binding.id) + tags)
                .filter { it.namespace == HubTagNamespaces.SOLDI_CATEGORY }
                .map { it.id }
                .distinct()
            require(categoryIds.size <= 1) { "Choose one primary Finance category" }
            val inserted = dao.assign(tags.map { HubTagAssignment(binding.id, it.id, assignedAt, provenance) })
            if (inserted.any { it != -1L }) dao.refreshUsage()
        }
    }

    suspend fun remove(target: HubEntityRef, tagIds: Collection<String>) {
        val binding = binding(target) ?: return
        if (tagIds.isEmpty()) return
        db.withTransaction {
            if (dao.bulkUnassign(listOf(binding.id), tagIds.distinct()) > 0) dao.refreshUsage()
        }
    }

    suspend fun clear(target: HubEntityRef) {
        val assigned = tags(target)
        remove(target, assigned.map(HubTagEntity::id))
    }

    suspend fun bulkAdd(targets: Collection<HubEntityRef>, tagIds: Collection<String>, provenance: String = HubTagProvenance.MANUAL) {
        targets.distinct().forEach { assign(it, tagIds, provenance) }
    }

    suspend fun bulkRemove(targets: Collection<HubEntityRef>, tagIds: Collection<String>) {
        val bindingIds = targets.distinct().mapNotNull { binding(it)?.id }
        if (bindingIds.isEmpty() || tagIds.isEmpty()) return
        db.withTransaction {
            if (dao.bulkUnassign(bindingIds, tagIds.distinct()) > 0) dao.refreshUsage()
        }
    }

    suspend fun copy(from: HubEntityRef, to: HubEntityRef) {
        val source = binding(from) ?: return
        val compatible = dao.tagsForBinding(source.id).filter { runCatching { requireCompatible(to, it) }.isSuccess }
        assign(to, compatible.map(HubTagEntity::id))
    }

    suspend fun tags(target: HubEntityRef): List<HubTagEntity> =
        binding(target)?.let { dao.tagsForBinding(it.id) }.orEmpty()

    suspend fun backlinks(tagId: String): List<HubEntityRef> = dao.assignmentsForTag(tagId).map {
        HubEntityRef(it.moduleId, it.entityKind, it.canonicalId)
    }

    suspend fun rename(tagId: String, name: String) {
        val tag = requireNotNull(dao.tag(tagId))
        val normalized = normalize(name)
        require(normalized.isNotEmpty())
        val trimmed = name.trim()
        if (tag.name == trimmed && tag.normalizedName == normalized) return
        val collision = dao.tag(tag.namespace, normalized)
        require(collision == null || collision.id == tagId) { "Duplicate tag in ${tag.namespace}" }
        check(dao.rename(tagId, trimmed, normalized, System.currentTimeMillis()) == 1)
    }

    suspend fun archive(tagId: String, archived: Boolean) {
        val tag = requireNotNull(dao.tag(tagId))
        if (tag.archived == archived) return
        check(dao.setArchived(tagId, archived, System.currentTimeMillis()) == 1)
    }

    suspend fun pin(tagId: String, pinned: Boolean) {
        val tag = requireNotNull(dao.tag(tagId))
        if (tag.pinned == pinned) return
        check(dao.setPinned(tagId, pinned, System.currentTimeMillis()) == 1)
    }

    suspend fun deleteUnused(tagId: String): Boolean = dao.deleteUnused(tagId) == 1

    suspend fun addAlias(tagId: String, alias: String) {
        val tag = requireNotNull(dao.tag(tagId))
        val normalized = normalize(alias)
        require(normalized.isNotEmpty())
        dao.addAlias(HubTagAlias(tagId, tag.namespace, alias.trim(), normalized))
    }

    suspend fun merge(sourceId: String, targetId: String) {
        require(sourceId != targetId)
        db.withTransaction {
            val source = requireNotNull(dao.tag(sourceId))
            val target = requireNotNull(dao.tag(targetId))
            require(source.namespace == target.namespace) { "Cross-namespace merge is forbidden" }
            val movedAssignments = dao.moveAssignments(sourceId, targetId)
            val deletedAssignments = dao.deleteAssignments(sourceId)
            runCatching { dao.addAlias(HubTagAlias(targetId, target.namespace, source.name, source.normalizedName)) }
            dao.moveAliases(sourceId, targetId, target.namespace)
            check(dao.deleteUnused(sourceId) == 1)
            db.openHelper.writableDatabase.execSQL("INSERT INTO hub_entity_aliases(alias_canonical_id,canonical_id,reason,created_at) VALUES(?,?,?,?)", arrayOf<Any>(sourceId,targetId,"explicit tag merge",System.currentTimeMillis()))
            if (movedAssignments > 0 || deletedAssignments > 0) dao.refreshUsage()
        }
    }

    suspend fun addParent(childId: String, parentId: String) {
        require(childId != parentId)
        val child = requireNotNull(dao.tag(childId))
        val parent = requireNotNull(dao.tag(parentId))
        require(child.namespace == parent.namespace)
        require(dao.wouldCreateCycle(childId, parentId) == 0) { "Tag hierarchy cycle" }
        dao.addParent(HubTagParent(childId, parentId))
    }

    suspend fun matches(target: HubEntityRef, filter: HubTagFilter): Boolean {
        val assigned = tags(target).mapTo(mutableSetOf(), HubTagEntity::id)
        if (filter.noTags && assigned.isNotEmpty()) return false
        if (filter.exclude.any(assigned::contains)) return false
        return when {
            filter.include.isEmpty() -> true
            filter.mode == HubTagMatchMode.AND -> assigned.containsAll(filter.include)
            else -> filter.include.any(assigned::contains)
        }
    }

    private suspend fun binding(request: HubEntityRef): HubEntityBinding? {
        val ref = CanonicalIdentityCapsule.normalize(db.openHelper.readableDatabase, request)
        return db.hubContextDao().binding(ref.moduleId, ref.entityKind, ref.canonicalId)
    }

    private suspend fun ensureBinding(request: HubEntityRef, updatedAt: Long): HubEntityBinding {
        val ref = CanonicalIdentityCapsule.normalize(db.openHelper.readableDatabase, request)
        binding(ref)?.let { return it }
        val value = HubEntityBinding(UUID.randomUUID().toString(), ref.moduleId, ref.entityKind, ref.canonicalId, updatedAt = updatedAt)
        runCatching { db.hubContextDao().insertBinding(value) }
        return requireNotNull(binding(ref))
    }

    private fun requireCompatible(target: HubEntityRef, tag: HubTagEntity) {
        require(tag.isGlobal || tag.namespace == counterNamespace(target) || (target.moduleId == "soldi" && tag.namespace == HubTagNamespaces.SOLDI_CATEGORY)) {
            "Tag ${tag.id} is not compatible with ${target.moduleId}/${target.entityKind}"
        }
    }

    private fun counterNamespace(target: HubEntityRef): String {
        if (target.moduleId != "since_when" || target.entityKind != "counter") return namespaceForTarget(target)
        val canonical = CanonicalIdentityCapsule.normalize(db.openHelper.readableDatabase, target)
        return db.openHelper.readableDatabase.query(
            "SELECT mode FROM since_when_counters WHERE canonical_id=?", arrayOf(canonical.canonicalId),
        ).use { cursor ->
            require(cursor.moveToFirst()) { "Unknown counter" }
            com.gernalix.personalhub.contracts.database.CounterModes.namespace(cursor.getString(0))
        }
    }

    companion object {
        fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC)
            .lowercase().replace(Regex("\\s+"), " ")

        fun namespaceForModule(moduleId: String): String = when (moduleId) {
            "people" -> HubTagNamespaces.PEOPLE
            "places" -> HubTagNamespaces.PLACES
            "soldi" -> HubTagNamespaces.SOLDI
            "substances" -> HubTagNamespaces.SUBSTANCES
            "since_when" -> HubTagNamespaces.SINCE_WHEN
            "countdown" -> HubTagNamespaces.COUNTDOWN
            else -> require(moduleId.startsWith("timer")) { "Unsupported tag module: $moduleId" }.let { HubTagNamespaces.TIMER_NOW }
        }

        fun namespaceForTarget(ref: HubEntityRef): String = if (ref.moduleId != "timer") {
            namespaceForModule(ref.moduleId)
        } else when (ref.entityKind) {
            "quick_event_template", "quick_event_entry", "quick_event_macro" -> HubTagNamespaces.TIMER_EVENTS
            "life_period", "counter" -> HubTagNamespaces.SINCE_WHEN
            else -> HubTagNamespaces.TIMER_NOW
        }

        private fun requireNamespace(namespace: String) = require(namespace in HubTagNamespaces.all) { "Unknown tag namespace: $namespace" }
        private fun nearDuplicateDistance(value: String) = if (value.length < 6) 1 else 2

        private fun levenshtein(left: String, right: String): Int {
            var previous = IntArray(right.length + 1) { it }
            left.forEachIndexed { leftIndex, leftChar ->
                val current = IntArray(right.length + 1)
                current[0] = leftIndex + 1
                right.forEachIndexed { rightIndex, rightChar ->
                    current[rightIndex + 1] = minOf(
                        current[rightIndex] + 1,
                        previous[rightIndex + 1] + 1,
                        previous[rightIndex] + if (leftChar == rightChar) 0 else 1,
                    )
                }
                previous = current
            }
            return previous.last()
        }
    }
}

internal class HubTagAdapter(
    private val context: Context,
    private val dao: HubTagDao = PersonalHubDatabase.get(context).hubTagDao(),
) : HubEntityAdapter {
    override val moduleId = "tags"
    override val entityKind = "tag"
    override val capabilities = setOf("facet", "tag", "search", "create")

    override suspend fun exists(canonicalId: String) = dao.tag(canonicalId) != null
    override suspend fun lifecycle(canonicalId: String) = if (dao.tag(canonicalId)?.archived == true) HubEntityLifecycle.ARCHIVED else HubEntityLifecycle.ACTIVE

    override suspend fun summaries(canonicalIds: Set<String>): Map<String, HubEntitySummary> = buildMap {
        // Keep each query below the SQLite bind parameter limit on older devices.
        for (ids in canonicalIds.chunked(900)) {
            for (tag in dao.tagsByIds(ids)) put(tag.id, tag.toHubSummary())
        }
    }

    override suspend fun search(query: String, limit: Int): List<HubEntitySummary> {
        require(limit >= 0)
        val normalized = SharedTagEngine.normalize(query.removePrefix("#"))
        return dao.searchActiveAcrossNamespaces(normalized, limit).map { it.toHubSummary() }
    }

    override suspend fun openTarget(canonicalId: String): HubOpenTarget? = HubOpenTarget(
        "personalhub://tags/${android.net.Uri.encode(canonicalId)}",
        "com.gernalix.personalhub.HubTagsActivity",
    )

    override suspend fun sinceWhenSource(canonicalId: String): SinceWhenSourceDescriptor? {
        val tag = dao.tag(canonicalId) ?: return null
        val assignments = dao.assignmentsForTag(canonicalId)
        val firstUsed = assignments.minOfOrNull { it.assignedAt }
        val sources = buildList {
            if (firstUsed != null) add(SinceWhenTimestampSource("first_used", context.getString(com.gernalix.personalhub.core.hubcontext.R.string.since_when_first_used), firstUsed, true))
            add(SinceWhenTimestampSource("tag_created", context.getString(com.gernalix.personalhub.core.hubcontext.R.string.since_when_tag_created), tag.createdAt, firstUsed == null))
        }
        return SinceWhenSourceDescriptor("$moduleId/$entityKind", tag.id, tag.name, sources)
    }

    private fun HubTagEntity.toHubSummary() = HubEntitySummary(
        HubEntityRef(moduleId, entityKind, id),
        name,
        namespace,
        if (archived) HubEntityLifecycle.ARCHIVED else HubEntityLifecycle.ACTIVE,
        mapOf("facet_type" to "tag", "icon" to (icon ?: "🏷"), "namespace" to namespace, "usage_count" to usageCount.toString()),
    )
}
