package com.supercontacts.app.hub

import com.gernalix.personalhub.core.hubcontext.*
import com.supercontacts.app.data.repository.*
import org.junit.Assert.*
import org.junit.Test

class PeopleValuesTest {
    private val person = ContactSummary(1, "a", "Morgan", "Morgan", phone = "+1 202 555 0100",
        company = "Studio", address = "Oak Road 12, 1000 Nord, Denmark",
        address2 = "Oak Road 14, 1000 Nord, Denmark", nationality = "Denmark",
        nationalityCountryCode = "DK", age = ContactAge(ContactAgeSource.MANUAL, "33", 0, 33))

    @Test fun residenceAndNationalityAreDistinctAndTwoAddressesDoNotCountAsTwoPeople() {
        val fields = person.sharedFields(emptyList(), null)
        val country = fields.single { it.field == "address.country" }
        assertNotEquals(country.key, fields.single { it.field == "nationality" }.key)
        assertEquals("33", fields.single { it.field == "age" }.label)
        assertFalse(fields.any { it.label in setOf(person.phone, person.displayName) })
        val street = fields.single { it.field == "address.road" }
        assertEquals(street.key, fields.single { it.field == "address_2.road" }.key)
        val index = HubValueBuilder()
        index.record(HubValueRecord(personRef("a"), person.displayName), fields)
        assertFalse(index.build().repeated(street))
        val other = person.copy(address = "Oak Road 12, 2000 South, Denmark", address2 = "")
        index.record(HubValueRecord(personRef("b"), other.displayName), other.sharedFields(emptyList(), null))
        assertFalse(index.build().repeated(street))
        assertTrue(index.build().repeated(country))
        index.record(HubValueRecord(personRef("c"), "Sam"), other.copy(address2 = person.address).sharedFields(emptyList(), null))
        assertEquals(setOf("a", "c"), index.build().matches(street.key).map { it.ref.canonicalId }.toSet())
    }

    @Test fun valuesRequireTheOriginalUniversalDefinitionAndKeepPersonalTagsSeparate() {
        val a = ContactCustomField("a", "Interest", ContactCustomFieldKind.GENERIC, true, "Music", "", null)
        assertNotEquals(a.linkedValue()!!.key, a.copy(id = "b").linkedValue()!!.key)
        assertEquals(a.linkedValue()!!.key, a.copy(value = " music ").linkedValue()!!.key)
        assertNull(a.copy(universal = false).linkedValue())
        assertNull(a.copy(kind = ContactCustomFieldKind.LINK).linkedValue())
        assertNull(a.copy(title = "Username").linkedValue())
        assertNull(a.copy(value = "me@example.org").linkedValue())
        val tag = ContactTag("a", "Music").linkedTag()
        assertTrue(tag.personalTag)
        assertNotEquals(tag.key, a.linkedValue()!!.key)
    }

    @Test fun literalMatchesDoNotCreateRelationshipsOrInferPrefixesFromLocalNumbers() {
        val name = person.copy(names = ContactName("Alex")).sharedFields(emptyList(), null).single { it.field == FIRST_NAME_FIELD }
        assertTrue(contactLiteralFields("name", "Alex").isEmpty())
        val alias = contactLiteralFields("nickname", "Alex").single()
        assertNotEquals(name.key, alias.key)
        assertNull(name.ref)
        val phone = contactLiteralFields("phone", "+45 12 34 56 78")
        assertEquals("+45", phone.single { it.field == "people.dial" }.label)
        assertEquals(phone.first().key, contactLiteralFields("phone", "004512345678").first().key)
        assertNotEquals(phone.first().key, contactLiteralFields("phone", "4512345678").single().key)
        val email = contactLiteralFields("email", "test@Example.org").single()
        assertEquals("example.org", email.label)
        assertNotEquals(email.key, contactLiteralFields("link","https://example.org/").first().key)
        assertTrue(contactLiteralFields("link","https://private@example.org/access").isEmpty())
        assertEquals(1,contactLiteralFields("link","https://example.org/?key=example").size)
    }

    @Test fun firstAndLastNamesAreIndependentScalarMatchesAcrossDistinctContacts() {
        val index = HubValueBuilder()
        fun add(id: String, names: ContactName): List<HubValue> {
            val row = person.copy(publicId = id, displayName = names.fullName, names = names)
            val values = row.sharedFields(emptyList(), null).filter { it.field in nameFields }
            index.record(HubValueRecord(personRef(id), row.displayName), values)
            return values
        }
        val (first, last) = add("a", ContactName("Alex", "De Luca"))
        add("b", ContactName("De Luca", "Alex"))
        assertFalse(index.build().repeated(first))
        assertFalse(index.build().repeated(last))
        add("c", ContactName("ALEX", "Rossi"))
        add("d", ContactName("Nora", "de  luca"))
        assertEquals(setOf("a", "c"), index.build().matches(first.key).map { it.ref.canonicalId }.toSet())
        assertEquals(setOf("a", "d"), index.build().matches(last.key).map { it.ref.canonicalId }.toSet())
        assertEquals(1, add("e", ContactName("Kai")).size)
        assertTrue(add("f", ContactName()).isEmpty())
        assertNotEquals(first.key, last.key)
        assertNull(first.ref)
        assertNull(last.ref)
        assertTrue(person.sharedFields(emptyList(), null).none { it.field in nameFields })
    }
}
