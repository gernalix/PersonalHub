package com.gernalix.personalhub.core.hubcontext

import androidx.core.content.edit
import androidx.core.net.toUri
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.room.withTransaction
import com.gernalix.personalhub.contracts.database.HubCreateRequest
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.contracts.database.HubExternalIdentity
import com.gernalix.personalhub.contracts.database.HubResourceKinds
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class WorkflowyIntegrationConfiguration(
    val enabled: Boolean,
    val hasApiKey: Boolean,
    val target: String,
)

data class WorkflowyCreatedNode(val id: String, val deepLink: String)

object WorkflowyIntegrationSettings {
    const val DEFAULT_TARGET = "today"
    private const val PREFS = "workflowy_integration"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TARGET = "target"
    private const val KEY_HAS_API_KEY = "has_api_key"
    private const val KEY_GENERATION = "credential_generation"
    private const val ALIAS = "personalhub.workflowy.api"
    private const val SECRET_FILE = "workflowy-api.enc"
    private val enabledObservers = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    private fun credentialMetadata(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** A random device-local generation, never a derivative of the secret. */
    fun credentialGeneration(context: Context): String =
        credentialMetadata(context).getString(KEY_GENERATION, null) ?: "original"

    private fun portableChoice(key: String, value: Any?) =
        (key == KEY_ENABLED && value is Boolean) || (key == KEY_TARGET && value is String)

    private fun prefs(context: Context) = DatabasePreferences.fromLegacy(context, PREFS, ::portableChoice)

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        snapshot.seedLegacyPreferences(context, PREFS, ::portableChoice)
    }

    /** Snapshot only user choices. Credentials and their presence flag stay on this device. */
    fun prepareBackup(context: Context) { prefs(context) }

    /** Existing UI observers must re-read the newly mounted profile after a switch/import. */
    fun refreshEnabled(context: Context) {
        prepareBackup(context)
        enabledObservers.forEach { it() }
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun target(context: Context): String =
        prefs(context).getString(KEY_TARGET, DEFAULT_TARGET).orEmpty().trim().ifBlank { DEFAULT_TARGET }

    fun configuration(context: Context): WorkflowyIntegrationConfiguration =
        WorkflowyIntegrationConfiguration(
            enabled = isEnabled(context),
            hasApiKey = credentialMetadata(context).getBoolean(KEY_HAS_API_KEY, false),
            target = target(context),
        )

    fun setEnabled(context: Context, enabled: Boolean) {
        val preferences = prefs(context)
        if (preferences.getBoolean(KEY_ENABLED, false) == enabled) return
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        enabledObservers.forEach { it() }
    }

    fun save(context: Context, apiKey: String, target: String) {
        val normalizedTarget = target.trim().ifBlank { DEFAULT_TARGET }
        require(validTarget(normalizedTarget)) { "Invalid Workflowy target" }
        val existing = runCatching { apiKey(context) }.getOrDefault("")
        val normalizedKey = apiKey.trim().ifBlank { existing }
        require(normalizedKey.isNotBlank() && normalizedKey.none { it.isISOControl() }) {
            "Invalid Workflowy API key"
        }
        if (existing != normalizedKey) {
            credentialMetadata(context).edit(commit = true) {
                putBoolean(KEY_HAS_API_KEY, false)
                putString(KEY_GENERATION, java.util.UUID.randomUUID().toString())
            }
        }
        writeSecret(context, normalizedKey)
        prefs(context).edit().putString(KEY_TARGET, normalizedTarget).apply()
        credentialMetadata(context).edit { putBoolean(KEY_HAS_API_KEY, true) }
    }

    fun clearApiKey(context: Context) {
        secretFile(context).baseFile.delete()
        credentialMetadata(context).edit(commit = true) {
            putBoolean(KEY_HAS_API_KEY, false)
            putString(KEY_GENERATION, java.util.UUID.randomUUID().toString())
        }
    }

    fun observeEnabled(context: Context, onChanged: (Boolean) -> Unit): () -> Unit {
        val app = context.applicationContext
        val observer = { onChanged(isEnabled(app)) }
        enabledObservers += observer
        observer()
        return { enabledObservers -= observer }
    }

    internal fun apiKey(context: Context): String {
        val file = secretFile(context)
        if (!file.baseFile.exists()) return ""
        val bytes = file.readFully()
        require(bytes.size > 12) { "Invalid Workflowy credential" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        }
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    internal fun validTarget(value: String): Boolean =
        value.isNotBlank() && value.length <= 500 && value.none { it.isISOControl() || it.isWhitespace() }

    private fun writeSecret(context: Context, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val file = secretFile(context)
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun secretFile(context: Context) =
        AtomicFile(File(context.applicationContext.noBackupFilesDir, SECRET_FILE))

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }
}

object WorkflowyLinkPolicy {
    private val workflowyUrlRegex =
        Regex("""https?://(?:[A-Za-z0-9-]+\.)*workflowy\.com/[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private val shortIdRegex = Regex("[0-9a-fA-F]{12}")
    private val fullIdRegex = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

    fun normalize(raw: String): String? {
        val normalized = raw.trim().trimEnd('.', ',', ';', ')', ']', '}')
        val uri = runCatching { (normalized).toUri() }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "workflowy.com" && !host.endsWith(".workflowy.com")) return null
        return normalized
    }

    fun extractFromSharedText(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        normalize(text)?.let { return it }
        return workflowyUrlRegex.find(text)?.value?.let(::normalize)
    }

    fun deepLink(nodeId: String): String {
        val normalized = nodeId.trim()
        require(fullIdRegex.matches(normalized)) { "Invalid Workflowy node id" }
        return "https://workflowy.com/#/" + normalized.takeLast(12)
    }

    fun shortId(rawUrl: String): String? {
        val normalized = normalize(rawUrl) ?: return null
        val uri = (normalized).toUri()
        if (uri.path != "/" || uri.query != null) return null
        val fragment = uri.fragment ?: return null
        val shortId = fragment.removePrefix("/")
        return shortId.takeIf { fragment.startsWith('/') && shortIdRegex.matches(it) }?.lowercase()
    }

    internal fun isFullId(value: String): Boolean = fullIdRegex.matches(value)

    fun isWorkflowyResource(summary: HubEntitySummary): Boolean =
        summary.ref.moduleId == "hub" &&
            summary.ref.entityKind == "resource" &&
            normalize(summary.attributes["value"].orEmpty()) != null
}

object WorkflowyApiClient {
    suspend fun createNode(context: Context, name: String): WorkflowyCreatedNode =
        createNodeInternal(context, name, allowEmpty = false)

    suspend fun createEmptyNode(context: Context): WorkflowyCreatedNode =
        createNodeInternal(context, "", allowEmpty = true)

    private suspend fun createNodeInternal(context: Context, name: String, allowEmpty: Boolean): WorkflowyCreatedNode =
        withContext(Dispatchers.IO) {
            val text = name.trim()
            require(allowEmpty || text.isNotBlank()) { "Workflowy note cannot be empty" }
            val config = WorkflowyIntegrationSettings.configuration(context)
            require(config.enabled) { "Workflowy integration is disabled" }
            require(config.hasApiKey) { "Workflowy API key is not configured" }
            val body = nodeBody(text, config.target, allowEmpty)
            val nodeId = parseCreatedNodeId(request(context, "POST", body = body))
            WorkflowyCreatedNode(nodeId, WorkflowyLinkPolicy.deepLink(nodeId))
        }

    suspend fun resolveDeepLink(context: Context, rawUrl: String): String = withContext(Dispatchers.IO) {
        val shortId = WorkflowyLinkPolicy.shortId(rawUrl) ?: error("Invalid Workflowy node link")
        parseResolvedNodeId(request(context, "GET", shortId), shortId)
    }

    suspend fun deleteFromDeepLink(context: Context, rawUrl: String) {
        deleteNode(context, resolveDeepLink(context, rawUrl))
    }

    suspend fun deleteNode(context: Context, nodeId: String) = withContext(Dispatchers.IO) {
        val id = nodeId.trim()
        require(WorkflowyLinkPolicy.isFullId(id)) { "Invalid Workflowy node id" }
        request(context, "DELETE", id)
    }

    internal fun request(context: Context, method: String, id: String? = null, body: String? = null, suffix: String = "", query: String = ""): String {
        val config = WorkflowyIntegrationSettings.configuration(context)
        require(config.enabled) { "Workflowy integration is disabled" }
        require(config.hasApiKey) { "Workflowy API key is not configured" }
        val token = WorkflowyIntegrationSettings.apiKey(context)
        val endpoint = "https://workflowy.com/api/v1/nodes" + (id?.let { "/$it" } ?: "") + suffix + query
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer " + token)
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                // A lost POST response is reconciled by the projection, never transparently replayed.
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val retryAt = workflowyRetryAt(code, connection.getHeaderField("Retry-After"), System.currentTimeMillis())
                throw WorkflowyHttpError(code, retryAt)
            }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseCreatedNodeId(raw: String): String {
        val id = JSONObject(raw).optString("item_id").trim()
        require(WorkflowyLinkPolicy.isFullId(id)) { "Workflowy API response has no valid item_id" }
        return id
    }

    internal fun nodeBody(text: String, configuredTarget: String, allowEmpty: Boolean): String =
        JSONObject()
            .put("parent_id", if (allowEmpty) WorkflowyIntegrationSettings.DEFAULT_TARGET else configuredTarget)
            .put("name", text)
            .put("position", "top")
            .toString()

    internal fun parseResolvedNodeId(raw: String, shortId: String): String {
        val id = JSONObject(raw).getJSONObject("node").optString("id").trim()
        require(WorkflowyLinkPolicy.isFullId(id) && id.takeLast(12).equals(shortId, ignoreCase = true)) {
            "Workflowy API response does not match node link"
        }
        return id
    }

}

object WorkflowyHubBridge {
    private val linkMutex = Mutex()

    /** Resolve the current link when an alert fires, so edits and the OFF gate take effect immediately. */
    suspend fun notificationUrl(context: Context, anchor: HubEntityRef): String? {
        if (!WorkflowyIntegrationSettings.isEnabled(context)) return null
        return links(anchor).singleOrNull()?.second?.attributes?.get("value")
            ?.let(WorkflowyLinkPolicy::normalize)
    }

    private suspend fun links(anchor: HubEntityRef): List<Pair<HubContextView, HubEntitySummary>> =
        HubContextRuntime.contexts(anchor).flatMap { view ->
            view.members.filter { it.ref != anchor && WorkflowyLinkPolicy.isWorkflowyResource(it) }
                .map { view to it }
        }.sortedWith(compareBy({ it.first.context.id }, { it.second.ref.canonicalId }))

    internal fun actionNames(linkCount: Int): List<String> = when (linkCount) {
        0 -> listOf("Link node (auto)", "Link node (manual)")
        else -> listOf("Open node", "Delink node", "Delete node")
    }

    suspend fun createAttachAndOpen(context: Context, anchor: HubEntityRef): Boolean {
        require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
        val existing = links(anchor).map { it.second }.distinctBy { it.ref }
        if (existing.size == 1) return open(context, existing.single().attributes["value"].orEmpty())
        if (existing.size > 1) error("More than one Workflowy node is linked to this entity")

        val summary = HubContextRuntime.adapter(anchor.moduleId, anchor.entityKind)
            .summaries(setOf(anchor.canonicalId))[anchor.canonicalId]
            ?: error("PersonalHub entity could not be resolved")
        val created = createNote(context, anchor, summary.label)
        return open(context, created.deepLink)
    }
    suspend fun createNote(context: Context, anchor: HubEntityRef, text: String): WorkflowyCreatedNode {
        val created = WorkflowyApiClient.createNode(context, text)
        try {
            attachCreatedNode(context, anchor, created, labelFor(text))
        } catch (error: CancellationException) {
            withContext(NonCancellable) { runCatching { WorkflowyApiClient.deleteNode(context, created.id) } }
            throw error
        } catch (error: Exception) {
            runCatching { WorkflowyApiClient.deleteNode(context, created.id) }
            throw error
        }
        return created
    }

    suspend fun createEmptyAndOpen(context: Context, anchor: HubEntityRef): WorkflowyCreatedNode {
        val created = WorkflowyApiClient.createEmptyNode(context)
        try {
            attachCreatedNode(context, anchor, created, "Workflowy")
        } catch (error: CancellationException) {
            withContext(NonCancellable) { runCatching { WorkflowyApiClient.deleteNode(context, created.id) } }
            throw error
        } catch (error: Exception) {
            runCatching { WorkflowyApiClient.deleteNode(context, created.id) }
            throw error
        }
        if (!open(context, created.deepLink)) error("Could not open Workflowy node")
        return created
    }

    private suspend fun attachCreatedNode(context: Context, anchor: HubEntityRef, node: WorkflowyCreatedNode, label: String) =
        PersonalHubDatabase.get(context).withTransaction {
            val resource = attachUrl(context, anchor, node.deepLink, label)
            val now = System.currentTimeMillis()
            com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule(context).linkExternal(
                HubExternalIdentity(canonicalId=resource.ref.canonicalId,entityKind="hub/resource",system="workflowy",sourceScope="nodes",externalId=node.id,linkMethod="provider-created",createdAt=now,updatedAt=now),
            )
            resource
        }

    suspend fun attachUrl(
        context: Context,
        anchor: HubEntityRef,
        rawUrl: String,
        label: String = "Workflowy",
    ): HubEntitySummary = linkMutex.withLock {
        require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
        val normalized = WorkflowyLinkPolicy.normalize(rawUrl)?.takeIf { WorkflowyLinkPolicy.shortId(it) != null }
            ?: error("Invalid Workflowy node link")
        val existing = links(anchor)
        check(existing.size <= 1) { "Legacy Workflowy links need manual review" }
        existing.firstOrNull { it.second.attributes["value"] == normalized }?.let { return@withLock it.second }
        check(existing.isEmpty()) { "A Workflowy node is already linked to this entity" }

        PersonalHubDatabase.get(context).withTransaction {
            val created = createDetachedResource(normalized, label)
            HubContextRuntime.createContext(
                listOf(anchor to "", created.ref to ""),
                title = "Workflowy",
            )
            created
        }
    }

    suspend fun delink(context: Context, anchor: HubEntityRef, resourceRef: HubEntityRef) = linkMutex.withLock {
        require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
        val view = links(anchor).firstOrNull { it.second.ref == resourceRef }?.first
            ?: error("Workflowy link is no longer present")
        check(view.members.size == 2 && view.context.title == "Workflowy") {
            "This legacy link needs manual review"
        }
        HubContextRuntime.deleteContext(view.context.id)
    }

    suspend fun deleteLinkedNode(context: Context, anchor: HubEntityRef, resourceRef: HubEntityRef) =
        deleteLinkedNodeUsing(context, anchor, resourceRef, WorkflowyApiClient::deleteFromDeepLink)

    internal suspend fun deleteLinkedNodeUsing(
        context: Context,
        anchor: HubEntityRef,
        resourceRef: HubEntityRef,
        remoteDelete: suspend (Context, String) -> Unit,
    ) = linkMutex.withLock {
        require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
        val pair = links(anchor).firstOrNull { it.second.ref == resourceRef }
            ?: error("Workflowy link is no longer present")
        check(pair.first.members.size == 2 && pair.first.context.title == "Workflowy") {
            "This legacy link needs manual review"
        }
        val url = pair.second.attributes["value"].orEmpty()
        deleteRemoteThenLocal(
            remote = { remoteDelete(context, url) },
            local = { HubContextRuntime.deleteContext(pair.first.context.id) },
        )
    }

    internal suspend fun deleteRemoteThenLocal(remote: suspend () -> Unit, local: suspend () -> Unit) {
        remote()
        local()
    }

    suspend fun createDetachedResource(rawUrl: String, label: String = "Workflowy"): HubEntitySummary {
        // Also used by the share target: the global gate applies below the UI layer.
        val context = requireNotNull(appContextForBridge())
        require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
        val normalized = WorkflowyLinkPolicy.normalize(rawUrl) ?: error("Invalid Workflowy URL")
        val adapter = HubContextRuntime.adapter("hub", "resource")
        return adapter.create(
            HubCreateRequest(
                suggestedLabel = label,
                extras = mapOf("kind" to HubResourceKinds.WEB_URL, "value" to normalized),
            ),
        ) ?: error("Could not create Workflowy resource")
    }

    suspend fun deleteDetachedResource(ref: HubEntityRef) {
        require(WorkflowyIntegrationSettings.isEnabled(requireNotNull(appContextForBridge()))) {
            "Workflowy integration is disabled"
        }
        if (ref.moduleId == "hub" && ref.entityKind == "resource") {
            (HubContextRuntime.adapter("hub", "resource") as? ResourceHubAdapter)?.delete(ref.canonicalId)
        }
    }

    fun open(context: Context, rawUrl: String): Boolean {
        if (!WorkflowyIntegrationSettings.isEnabled(context)) return false
        val normalized = WorkflowyLinkPolicy.normalize(rawUrl) ?: return false
        val uri = (normalized).toUri()
        val explicit = Intent(Intent.ACTION_VIEW, uri)
            .setPackage("com.workflowy.android")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (runCatching { context.startActivity(explicit); true }.getOrDefault(false)) return true
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    private fun labelFor(text: String): String =
        "Workflowy · " + text.trim().lineSequence().first().take(60)

    private fun appContextForBridge(): Context? = HubContextRuntime.workflowyContext()
}
