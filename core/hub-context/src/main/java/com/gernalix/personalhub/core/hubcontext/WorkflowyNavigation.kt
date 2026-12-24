package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Read-only shortcuts to synced originals. Independent of user-created Hub resources:
 * the normal detach/delete menu must never be able to delete a projection node. */
object WorkflowyNavigation {
    private const val NAMESPACE = "workflowy_export_links"

    /** A sheet can stay open across an account change. Never follow a stale shortcut. */
    suspend fun open(context: Context, ref: HubEntityRef, expected: String) {
        val profile = DatabaseProfiles.activeProfileId(context)
        val generation = WorkflowyIntegrationSettings.credentialGeneration(context)
        val current = withContext(Dispatchers.IO) { links(context, listOf(ref))[ref] }
        if (current != expected) return
        DatabaseProfiles.runIfActiveProfile(context, profile) {
            if (generation == WorkflowyIntegrationSettings.credentialGeneration(context) &&
                WorkflowyIntegrationSettings.isEnabled(context)
            ) WorkflowyHubBridge.open(context, expected)
        }
    }

    private fun digest(value: String): String = android.util.Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)),
        android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE,
    )

    private fun key(ref: HubEntityRef) = digest(HubDeepLinkContract.entityUri(ref).toString())
    private fun binding(profile: String, generation: String) = digest("$profile\u0000$generation")

    fun replace(context: Context, profile: String, generation: String, originals: Map<HubEntityRef, String>) {
        DatabaseGate.access {
            check(DatabaseProfiles.activeProfileId(context) == profile &&
                WorkflowyIntegrationSettings.credentialGeneration(context) == generation)
            val rows = originals.entries.associate { (ref, id) ->
                check(WorkflowyLinkPolicy.isFullId(id))
                key(ref) to id
            } + ("binding" to binding(profile, generation))
            val prefs = DatabasePreferences(context, NAMESPACE)
            if (prefs.all != rows) {
                val editor = prefs.edit().clear()
                rows.forEach { (k, v) -> editor.putString(k, v) }
                check(editor.commit())
            }
        }
    }

    fun links(context: Context, refs: Collection<HubEntityRef>): Map<HubEntityRef, String> =
        DatabaseGate.accessIfOpen {
            val config = WorkflowyIntegrationSettings.configuration(context)
            if (!config.enabled || !config.hasApiKey ||
                !DatabasePreferences(context, "workflowy_export").getBoolean("enabled", false)
            ) return@accessIfOpen emptyMap<HubEntityRef, String>()
            val rows = DatabasePreferences(context, NAMESPACE).all
            val owner = binding(DatabaseProfiles.activeProfileId(context), WorkflowyIntegrationSettings.credentialGeneration(context))
            if (rows["binding"] != owner) return@accessIfOpen emptyMap()
            refs.mapNotNull { ref ->
                // Older Timer editors pass their local numeric key to HubContextLinks.
                val resolved = if (ref.moduleId == "timer" && ref.canonicalId.toLongOrNull() != null) {
                    runCatching { CanonicalIdentityCapsule.normalize(
                        PersonalHubDatabase.get(context).openHelper.readableDatabase, ref,
                    ) }.getOrNull() ?: return@mapNotNull null
                } else ref
                (rows[key(resolved)] as? String)?.takeIf(WorkflowyLinkPolicy::isFullId)
                    ?.let { ref to WorkflowyLinkPolicy.deepLink(it) }
            }.toMap()
        }.orEmpty()
}

/** Entry points on screens which do not have a general Hub link menu. */
@Composable
fun WorkflowyEntryButton(ref: HubEntityRef) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember(context) { mutableStateOf(false) }
    var url by remember(ref) { mutableStateOf<String?>(null) }
    DisposableEffect(context) {
        val dispose = WorkflowyIntegrationSettings.observeEnabled(context) { enabled = it }
        onDispose(dispose)
    }
    LaunchedEffect(ref, enabled) {
        url = if (enabled) withContext(Dispatchers.IO) { WorkflowyNavigation.links(context, listOf(ref))[ref] } else null
    }
    if (enabled) url?.let { destination ->
        TextButton(onClick = { scope.launch { WorkflowyNavigation.open(context, ref, destination) } }) {
            Text(stringResource(R.string.hub_workflowy_title))
        }
    }
}
