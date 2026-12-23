package com.supercontacts.app.hub

import android.content.Context
import com.supercontacts.app.R
import java.net.URI
import java.util.Locale
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*
import com.supercontacts.app.data.repository.*

internal fun personRef(id: String) = HubEntityRef("people", "person", id)

internal const val FIRST_NAME_FIELD = "people.firstName"
internal const val LAST_NAME_FIELD = "people.lastName"
internal val nameFields = setOf(FIRST_NAME_FIELD, LAST_NAME_FIELD)

internal fun ContactTag.linkedTag() = HubValue("tag", name, HubEntityRef("tags", "tag", id), true)

internal fun ContactCustomField.linkedValue(): HubValue? =
    if (universal && kind == ContactCustomFieldKind.GENERIC) hubCustomValue("people.custom", id, title, value) else null

internal fun ContactSummary.sharedFields(
    custom: List<ContactCustomField>, linked: HubPlaceAddress?,
): List<HubValue> = buildList {
    // Only the two actual name slots can participate. Phone, nickname and other title fallbacks stay separate.
    if (names.firstName.isNotBlank()) add(HubValue(FIRST_NAME_FIELD, names.firstName, captionRes = R.string.people_first_name))
    if (names.lastName.isNotBlank()) add(HubValue(LAST_NAME_FIELD, names.lastName, captionRes = R.string.people_last_name))
    if (company.isNotBlank()) add(HubValue("company", company))
    if (nationality.isNotBlank()) add(HubValue("nationality", nationality,
        HubValueKey.Field("people.nationality", "", hubValueName(nationalityCountryCode?.takeIf(String::isNotBlank) ?: nationality))))
    age?.years?.takeIf { it in 0..130 }?.let { add(HubValue("age", it.toString())) }
    if (linked != null) add(HubValue("address.place", linked.name.ifBlank { linked.address }, linked.ref))
    if (linked != null || address.isNotBlank()) addAll((linked?.parts ?: HubAddress.parse(address)).values("address", true))
    if (address2.isNotBlank()) addAll(HubAddress.parse(address2).values("address_2", true))
    custom.mapNotNullTo(this) { it.linkedValue() }
}

internal fun ContactCustomField.definitionValue(): HubValue? =
    takeIf { universal && value.isNotBlank() }?.let {
        hubField("people.definition", R.string.people_definition, title, id)
    }

private val explicitDialCode = Regex("""^(?:\+|00)([1-9]\d{0,2})(?=[\s.(\-])""")

/** Never derive a country or an identity from a person's displayed name. */
internal fun contactLiteralFields(type: String, raw: String): List<HubValue> = buildList {
    val value = raw.trim()
    if (value.isBlank()) return@buildList
    when (type) {
        ContactFieldType.Nickname -> add(HubValue("people.nickname", value))
        ContactFieldType.Phone -> {
            if (!value.matches(Regex("""[+0-9\s.()\-]+"""))) return@buildList
            val international = MessagingPhoneNormalizer.normalizeInternationalDigits(value)
            if (international != null) {
                add(hubField("people.phone", R.string.phone, value, "+$international"))
                explicitDialCode.find(value)?.groupValues?.get(1)?.let {
                    add(hubField("people.dial", R.string.people_dial, "+$it"))
                }
            } else if (value.count(Char::isDigit) >= 6) {
                add(hubField("people.phone", R.string.phone, value, value.filter(Char::isDigit), "local"))
            }
        }
        ContactFieldType.Email -> {
            val domain = value.substringAfter('@', "").lowercase(Locale.ROOT)
            if (value.count { it == '@' } == 1 && domain.matches(Regex("""[\p{L}\d.-]+\.[\p{L}]{2,}"""))) {
                add(hubField("people.emailDomain", R.string.people_email_domain, domain))
            }
        }
        ContactFieldType.Link -> {
            val uri = runCatching { URI(value) }.getOrNull() ?: return@buildList
            if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("https", "http") || uri.userInfo != null) return@buildList
            val host = uri.host?.lowercase(Locale.ROOT) ?: return@buildList
            add(hubField("link.domain", R.string.people_site, host))
            if (uri.rawQuery == null && uri.rawFragment == null) {
                add(hubField("link.resource", R.string.people_page, host + uri.path.orEmpty(), uri.toString()))
            }
        }
        ContactFieldType.Telegram -> add(hubField("people.platform", R.string.people_platform, "Telegram", "telegram"))
        ContactFieldType.InstagramUsername -> add(hubField("people.platform", R.string.people_platform, "Instagram", "instagram"))
        ContactFieldType.FacebookUserId -> add(hubField("people.platform", R.string.people_platform, "Facebook", "facebook"))
    }
}

internal suspend fun HubValueBuilder.loadPeopleValues(context: Context) {
    val places = hubPlaceAddresses(context)
    AppContainer.contactsRepository(context).valueContacts().forEach { (person, fields) ->
        val ref = personRef(person.publicId)
        record(HubValueRecord(ref, person.displayName, person.subtitle),
            person.sharedFields(fields, places[person.addressPlaceId]), person.id.toString())
        fields.mapNotNull { it.definitionValue() }.forEach { add(ref, it) }
        person.age?.birthDate?.year?.let { add(ref, hubField("people.born", R.string.people_born, it.toString())) }
    }
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    db.query("""SELECT c.public_id, f.field_type, f.value, f.source FROM contacts c
        JOIN contact_fields f ON c.id=f.contact_id WHERE c.deleted_at IS NULL
        AND f.custom_definition_id IS NULL AND f.field_type NOT IN ('note','photo') ORDER BY f.is_primary DESC, f.position""").use { rows ->
        while (rows.moveToNext()) {
            val ref = personRef(rows.getString(0))
            contactLiteralFields(rows.getString(1), rows.getString(2)).forEach { add(ref, it) }
            val source = rows.getString(3).orEmpty().trim()
            val sourceName = when (source) {
                "manual" -> R.string.people_manual
                "luoghi" -> R.string.people_places
                "import", "imported" -> R.string.people_imported
                else -> null
            }
            if (sourceName != null) add(ref, hubField("people.source", R.string.people_source, context.getString(sourceName), source))
        }
    }
    db.query("""SELECT DISTINCT c.public_id,m.platform,m.verification_status FROM contacts c
        JOIN contact_messaging_links m ON c.id=m.contact_id WHERE c.deleted_at IS NULL""").use { rows ->
        while (rows.moveToNext()) {
            val ref = personRef(rows.getString(0))
            val platform = rows.getString(1)
            val label = when (platform) {
                MessagingPlatform.WhatsApp -> "WhatsApp"
                MessagingPlatform.Telegram -> "Telegram"
                MessagingPlatform.Signal -> "Signal"
                else -> continue
            }
            val status = rows.getString(2)
            val verdict = when (status) {
                MessagingLinkVerificationStatus.ManuallyConfirmed -> R.string.people_confirmed
                MessagingLinkVerificationStatus.ManuallyRejected -> R.string.people_rejected
                MessagingLinkVerificationStatus.Unverified -> R.string.people_unverified
                else -> continue
            }
            if (status == MessagingLinkVerificationStatus.ManuallyConfirmed)
                add(ref, hubField("people.platform", R.string.people_platform, label, platform))
            add(ref, hubField("people.verified", R.string.people_verification,
                "$label · ${context.getString(verdict)}", status, platform))
        }
    }
    db.query("""SELECT DISTINCT c.public_id,i.initiative_type FROM contacts c JOIN contact_initiatives i
        ON c.id=i.contact_id WHERE c.deleted_at IS NULL""").use { rows ->
        while (rows.moveToNext()) {
            val type = rows.getString(1)
            val label = when (type) {
                "SELF" -> R.string.initiative_self
                "OTHER" -> R.string.initiative_other
                else -> continue
            }
            add(personRef(rows.getString(0)), hubField("people.initiative", R.string.people_initiative, context.getString(label), type))
        }
    }
}

object PeopleValueSource : HubValueSource {
    override fun contribute(context: Context, profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder) {
        if (targets.none { it.moduleId == "places" }) return
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query("""
            SELECT DISTINCT c.public_id, f.value, coalesce(
              (SELECT nullif(trim(n.value),'') FROM contact_fields n WHERE n.contact_id=c.id AND n.field_type IN ('name','nickname')
               ORDER BY n.field_type,n.is_primary DESC,n.position,n.id LIMIT 1),'')
            FROM contacts c JOIN contact_fields f ON c.id=f.contact_id JOIN places p ON p.uuid=f.value
            WHERE c.deleted_at IS NULL AND f.field_type='address' AND f.source='luoghi' AND f.custom_definition_id IS NULL
        """.trimIndent()).use { c ->
            while (c.moveToNext()) {
                val place = HubEntityRef("places", "place", c.getString(1))
                if (place in targets) index.link(place, HubValueRecord(personRef(c.getString(0)),
                    c.getString(2).ifBlank { context.getString(com.supercontacts.app.R.string.hub_unnamed_contact) }))
            }
        }
    }
}
