package com.supercontacts.app.data.repository

import java.io.Serializable

/** Separate editable values. The full label remains compatible with existing contact references. */
data class ContactName(val firstName: String = "", val lastName: String = "") : Serializable {
    val fullName: String get() = listOf(firstName.trim(), lastName.trim()).filter(String::isNotBlank).joinToString(" ")

    // A legacy writer can replace just the full label. Never reuse stale parts in that case.
    fun forLabel(label: String): ContactName =
        if (fullName.replace(spaces, " ") == label.trim().replace(spaces, " ")) this else fromLabel(label)

    companion object {
        private val spaces = Regex("[\\p{Z}\\s]+")

        /** Only the first separator matters. The entire remainder is the surname. */
        fun fromLabel(label: String): ContactName {
            val words = label.trim().split(spaces, limit = 2)
            return ContactName(words.first(), words.getOrNull(1).orEmpty())
        }

        internal fun fromFields(fields: Map<String, String>): ContactName =
            ContactName(fields[ContactFieldType.FirstName].orEmpty(), fields[ContactFieldType.LastName].orEmpty())
                .forLabel(fields[ContactFieldType.Name].orEmpty())
    }
}
