package com.supercontacts.app.data.repository

import com.supercontacts.app.data.local.ContactCustomFieldDefinitionEntity
import com.supercontacts.app.data.local.ContactFieldEntity
import java.net.URI

enum class ContactCustomFieldKind { GENERIC, LINK }

data class ContactCustomField(
    val id: String,
    val title: String,
    val kind: ContactCustomFieldKind,
    val universal: Boolean,
    val value: String,
    val description: String,
    val timestamp: ContactFieldTimestamp?,
)

data class ContactCustomFieldDraft(
    val title: String,
    val kind: ContactCustomFieldKind,
    val value: String,
    val description: String,
    val universal: Boolean,
)

internal object ContactCustomFields {
    fun forContact(
        contactId: Long,
        definitions: List<ContactCustomFieldDefinitionEntity>,
        values: List<ContactFieldEntity>,
    ): List<ContactCustomField> {
        val byDefinition = values.filter { it.contactId == contactId && it.customDefinitionId != null }
            .associateBy { it.customDefinitionId }
        return definitions.filter { it.ownerContactId == null || it.ownerContactId == contactId }
            .sortedWith(compareBy<ContactCustomFieldDefinitionEntity> { it.ownerContactId != null }.thenBy { it.position }.thenBy { it.id })
            .map { definition ->
                val row = byDefinition[definition.id]
                ContactCustomField(
                    id = definition.id,
                    title = definition.title,
                    kind = ContactCustomFieldKind.valueOf(definition.kind),
                    universal = definition.ownerContactId == null,
                    value = row?.value.orEmpty(),
                    description = row?.description.orEmpty(),
                    timestamp = row?.let { ContactFieldTimestamp(it.addedAt, it.editedAt) },
                )
            }
    }

    /** Mirrors the existing Link field's HTTPS fallback, but refuses unsafe destinations. */
    fun linkDestination(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        if (trimmed.startsWith("//")) return null
        val explicitScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(trimmed)
        val candidate = if (explicitScheme) trimmed else "https://$trimmed"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme in setOf("file", "content", "javascript", "data", "intent", "android-app", "about", "blob", "jar")) return null
        if (uri.rawAuthority.isNullOrBlank()) return null
        if (scheme in setOf("http", "https") && (uri.host.isNullOrBlank() || uri.userInfo != null)) return null
        return candidate
    }
}
