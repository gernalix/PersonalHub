package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.gernalix.personalhub.contracts.database.HubResource
import com.gernalix.personalhub.contracts.database.HubResourceKinds
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.Locale

enum class HubResourceEditResult { Saved, Missing, Changed, Invalid, Locked, Failed }

/** Local resource metadata only: never launches a link, acquires grants or changes linked entities. */
class HubResourceEditor(context: Context, private val database: PersonalHubDatabase = PersonalHubDatabase.get(context)) {
    private val app = context.applicationContext
    private val dao get() = database.hubResourceDao()

    suspend fun load(id: String): HubResource? = dao.resource(id)?.takeIf(::visible)

    fun valueEditable(resource: HubResource): Boolean = !resource.persistedPermission &&
        resource.kind in setOf(HubResourceKinds.NOTE, HubResourceKinds.WEB_URL, HubResourceKinds.ANDROID_URI) &&
        WorkflowyLinkPolicy.normalize(resource.value) == null

    suspend fun save(original: HubResource, title: String, value: String): HubResourceEditResult = database.withTransaction {
        val current = dao.resource(original.id)?.takeIf(::visible) ?: return@withTransaction HubResourceEditResult.Missing
        if (current != original) return@withTransaction HubResourceEditResult.Changed
        val nextTitle = if (title == current.title.orEmpty()) current.title else title.trim().takeIf(String::isNotEmpty)
        val nextValue = if (value == current.value || current.kind == HubResourceKinds.NOTE) value else value.trim()
        if (nextTitle == current.title && nextValue == current.value) return@withTransaction HubResourceEditResult.Saved
        if (nextValue != current.value) {
            if (!valueEditable(current) || WorkflowyLinkPolicy.normalize(nextValue) != null) return@withTransaction HubResourceEditResult.Locked
            if (nextValue.isBlank()) return@withTransaction HubResourceEditResult.Invalid
            val uri = if (current.kind == HubResourceKinds.NOTE) null else Uri.parse(nextValue)
            val valid = when (current.kind) {
                HubResourceKinds.NOTE -> true
                HubResourceKinds.WEB_URL -> uri?.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") && !uri?.host.isNullOrBlank()
                HubResourceKinds.ANDROID_URI -> !uri?.scheme.isNullOrBlank()
                else -> false
            }
            if (!valid) return@withTransaction HubResourceEditResult.Invalid
        }
        dao.update(current.copy(title = nextTitle, value = nextValue, updatedAt = System.currentTimeMillis()))
        HubResourceEditResult.Saved
    }

    private fun visible(resource: HubResource): Boolean = WorkflowyIntegrationSettings.isEnabled(app) ||
        WorkflowyLinkPolicy.normalize(resource.value) == null
}
