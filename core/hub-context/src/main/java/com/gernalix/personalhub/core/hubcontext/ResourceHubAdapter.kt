package com.gernalix.personalhub.core.hubcontext

import androidx.core.net.toUri
import android.content.Context
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.ui.photo.selectedPhotoType
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun isAppLinkScheme(scheme: String?): Boolean =
    !scheme.isNullOrBlank() && scheme.lowercase() !in setOf("content", "file", "data", "android.resource")

/** Older document rows keep their identity and existing links. To attach a photo
 * elsewhere, select it through the picker so the bytes and read grant are checked. */
internal fun HubEntitySummary.canAddFromSearch(): Boolean {
    if (ref.moduleId != "hub" || ref.entityKind != "resource") return true
    return when (attributes["resource_kind"]) {
        HubResourceKinds.SAF_DOCUMENT -> false
        HubResourceKinds.ANDROID_URI -> isAppLinkScheme(attributes["value"]?.toUri()?.scheme)
        else -> true
    }
}

class ResourceHubAdapter internal constructor(
    private val context: Context,
    private val database: PersonalHubDatabase?,
) : HubEntityAdapter {
    constructor(context: Context) : this(context, null)

    override val moduleId = "hub"
    override val entityKind = "resource"
    override val capabilities = setOf("resource", "external_information")
    private val dao get() = (database ?: PersonalHubDatabase.get(context)).hubResourceDao()

    override suspend fun exists(canonicalId: String) = dao.resource(canonicalId) != null
    override suspend fun lifecycle(canonicalId: String) =
        if (exists(canonicalId)) HubEntityLifecycle.ACTIVE else HubEntityLifecycle.DELETED

    override suspend fun summaries(canonicalIds: Set<String>) =
        if (canonicalIds.isEmpty()) emptyMap()
        else dao.resources(canonicalIds.toList()).filter(::visible).associate { it.id to it.summary() }

    override suspend fun search(query: String, limit: Int): List<HubEntitySummary> {
        val needle = query.trim()
        val resultLimit = limit.coerceIn(1, 100)
        val dao = dao
        if (WorkflowyIntegrationSettings.isEnabled(context)) {
            return dao.searchResourcePage(needle, null, null, resultLimit).map { it.summary() }
        }

        // Page through candidates until the visible results fill the limit.
        val pageSize = maxOf(resultLimit, 32)
        val results = ArrayList<HubEntitySummary>(resultLimit)
        var last: HubResource? = null
        while (true) {
            val page = dao.searchResourcePage(needle, last?.updatedAt, last?.id, pageSize)
            for (resource in page) {
                if (WorkflowyLinkPolicy.normalize(resource.value) != null) continue
                results.add(resource.summary())
                if (results.size == resultLimit) return results
            }
            if (page.size < pageSize) return results
            last = page.last()
        }
    }

    override suspend fun openTarget(canonicalId: String): HubOpenTarget? {
        val resource = dao.resource(canonicalId)?.takeIf(::visible) ?: return null
        return if (resource.kind == HubResourceKinds.NOTE) null else HubOpenTarget(resource.value)
    }

    override suspend fun create(request: HubCreateRequest): HubEntitySummary? {
        val kind = request.extras["kind"] ?: HubResourceKinds.NOTE
        val value = request.extras["value"]?.trim().orEmpty()
        if (
            value.isBlank() ||
            kind !in setOf(
                HubResourceKinds.WEB_URL,
                HubResourceKinds.ANDROID_URI,
                HubResourceKinds.NOTE,
                HubResourceKinds.SAF_DOCUMENT,
            )
        ) return null
        val uri = if (kind == HubResourceKinds.NOTE) null else runCatching { (value).toUri() }.getOrNull()
        if (kind == HubResourceKinds.WEB_URL && uri?.scheme !in setOf("http", "https")) return null
        if (kind == HubResourceKinds.ANDROID_URI && !isAppLinkScheme(uri?.scheme)) return null
        if (kind == HubResourceKinds.SAF_DOCUMENT) {
            if (uri == null || uri.scheme != "content") return null
            val photo = withContext(Dispatchers.IO) { selectedPhotoType(context.contentResolver, uri) }
            if (photo == null) return null
        }
        val now = System.currentTimeMillis()
        val resource = HubResource(
            UUID.randomUUID().toString(),
            kind,
            request.suggestedLabel?.trim()?.takeIf(String::isNotBlank),
            value,
            request.extras["persisted_permission"] == "true",
            now,
            now,
        )
        dao.insert(resource)
        return resource.summary()
    }

    suspend fun delete(canonicalId: String) {
        dao.delete(canonicalId)
        HubContextRuntime.canonicalDeletedIfInitialized(HubEntityRef(moduleId, entityKind, canonicalId))
    }

    private fun visible(resource: HubResource): Boolean =
        WorkflowyIntegrationSettings.isEnabled(context) ||
            WorkflowyLinkPolicy.normalize(resource.value) == null

    private fun HubResource.summary() = HubEntitySummary(
        HubEntityRef(moduleId, entityKind, id),
        title ?: value.lineSequence().first().take(80),
        when (kind) {
            HubResourceKinds.NOTE -> context.getString(R.string.hub_resource_note)
            else -> value
        },
        attributes = mapOf(
            "resource_kind" to kind,
            "value" to value,
            "persisted_permission" to persistedPermission.toString(),
        ),
    )
}
