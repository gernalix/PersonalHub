package com.gernalix.personalhub.workflowysync

import android.content.Context
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles

/** Each bucket is a separate, bounded preference row in personalhub.db. No exported
 * API key, personal content or parallel database. The header commits initial import last. */
internal interface WorkflowyJournal {
    fun read(part: String): String?
    fun write(part: String, value: String)
}

internal class ProfileJournal(
    private val context: Context,
    private val profile: String,
    private val current: () -> Boolean,
) : WorkflowyJournal {
    private fun <T> active(action: () -> T): T = DatabaseGate.access {
        check(current() && DatabaseProfiles.activeProfileId(context) == profile) { "Profile changed or sync stopped" }
        action()
    }
    private fun row(part: String) = DatabasePreferences(context, "workflowy.index.v3.$part")
    override fun read(part: String): String? = active { row(part).getString("data", null) }
    override fun write(part: String, value: String) = active {
        check(row(part).edit().putString("data", value).commit())
    }
}
