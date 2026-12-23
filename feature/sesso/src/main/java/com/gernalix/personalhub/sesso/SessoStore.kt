package com.gernalix.personalhub.sesso

import android.content.Context
import com.gernalix.personalhub.contracts.database.HubTimestamp
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.SexEncounter
import dev.formhaus.core.engine.FormSnapshot
import org.json.JSONObject

internal data class SessoDraft(val encounterId: String?, val originalUpdatedAt: Long?, val form: FormSnapshot)
internal data class SessoState(val profile: String, val encounters: List<SexEncounter>, val catalog: SessoCatalog, val draft: SessoDraft?, val invalidDraft: Boolean = false)

internal class SessoStore(private val context: Context) {
    private fun db() = PersonalHubDatabase.get(context)

    fun read(): SessoState = DatabaseGate.access {
        val database = db()
        val sql = database.openHelper.readableDatabase
        val encounters = database.sexEncounterDao().list()
        val people = sql.query("""
            SELECT c.public_id, coalesce(
              (SELECT nullif(trim(f.value),'') FROM contact_fields f WHERE f.contact_id=c.id AND f.field_type='name'
                ORDER BY f.is_primary DESC,f.position,f.id LIMIT 1),
              (SELECT nullif(trim(f.value),'') FROM contact_fields f WHERE f.contact_id=c.id AND f.field_type='nickname'
                ORDER BY f.is_primary DESC,f.position,f.id LIMIT 1), 'Unnamed contact')
            FROM contacts c WHERE c.deleted_at IS NULL ORDER BY 2 COLLATE NOCASE,c.id
        """.trimIndent()).use { c -> buildList { while (c.moveToNext()) add(Choice(c.getString(0), c.getString(1))) } }
        val places = sql.query("SELECT uuid,nickname,address FROM places WHERE archived=0 ORDER BY nickname COLLATE NOCASE").use { c ->
            buildList { while (c.moveToNext()) add(Choice(c.getString(0), listOfNotNull(c.getString(1),c.getString(2)).filter(String::isNotBlank).joinToString(" · ").ifBlank { "Unnamed Place" })) }
        }
        val sessions = sql.query("""
            SELECT canonical_id,title,start_ms FROM sessions WHERE deleted_at_ms IS NULL
              AND (canonical_id IN (SELECT timer_session_id FROM sex_encounters WHERE timer_session_id IS NOT NULL)
                   OR id IN (SELECT id FROM sessions WHERE deleted_at_ms IS NULL ORDER BY start_ms DESC LIMIT 250))
            ORDER BY start_ms DESC
        """.trimIndent()).use { c ->
            buildList { while (c.moveToNext()) add(Choice(c.getString(0), c.getString(1).ifBlank { "Sessione" } + " · " + HubTimestamp.format(c.getLong(2)))) }
        }
        val draftRaw = sql.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(DRAFT)).use { c ->
            if (!c.moveToFirst()) null else c.getString(0)
        }
        val draft = draftRaw?.let(::decodeDraft)
        SessoState(DatabaseProfiles.activeProfileId(context), encounters, SessoCatalog(people, places, sessions), draft, draftRaw != null && draft == null)
    }

    fun save(profile: String, value: SexEncounter, original: SexEncounter?, consumeDraft: Boolean) = DatabaseGate.access {
        require(DatabaseProfiles.activeProfileId(context) == profile) { "The active profile has changed" }
        val database = db()
        database.runInTransaction {
            val dao = database.sexEncounterDao()
            if (original == null) dao.insert(value)
            else {
                require(dao.byId(original.id) == original) { "The encounter changed elsewhere. Reopen it to try again." }
                check(dao.update(value) == 1)
            }
            if (consumeDraft) database.openHelper.writableDatabase.execSQL("DELETE FROM hub_preferences WHERE namespace=?", arrayOf(DRAFT))
        }
    }

    fun delete(profile: String, original: SexEncounter) = DatabaseGate.access {
        require(DatabaseProfiles.activeProfileId(context) == profile) { "The active profile has changed" }
        val database = db()
        database.runInTransaction {
            val dao = database.sexEncounterDao()
            require(dao.byId(original.id) == original) { "The encounter changed elsewhere. Reopen it to try again." }
            check(dao.delete(original.id) == 1)
        }
    }

    fun saveDraft(profile: String, original: SexEncounter?, snapshot: FormSnapshot) = DatabaseGate.access {
        require(DatabaseProfiles.activeProfileId(context) == profile) { "The active profile has changed" }
        val database = db()
        database.runInTransaction {
            if (original != null) require(database.sexEncounterDao().byId(original.id) == original) { "The encounter changed elsewhere" }
            val payload = JSONObject().put("encounter",original?.id ?: JSONObject.NULL)
                .put("updated_at", original?.updated_at ?: JSONObject.NULL).put("form",JSONObject(snapshot.toJson())).toString()
            require(payload.toByteArray(Charsets.UTF_8).size <= 262_144) { "Draft too large" }
            database.openHelper.writableDatabase.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",arrayOf(DRAFT,payload))
        }
    }

    fun discardDraft(profile: String) = DatabaseGate.access {
        require(DatabaseProfiles.activeProfileId(context) == profile) { "The active profile has changed" }
        db().openHelper.writableDatabase.execSQL("DELETE FROM hub_preferences WHERE namespace=?",arrayOf(DRAFT))
    }

    private fun decodeDraft(raw: String): SessoDraft? = runCatching {
        val json = JSONObject(raw)
        val id = if (json.isNull("encounter")) null else json.getString("encounter")
        val updated = if (json.isNull("updated_at")) null else json.getLong("updated_at")
        SessoDraft(id,updated,requireNotNull(FormSnapshot.fromJson(json.getJSONObject("form").toString())))
    }.getOrNull()

    private companion object { const val DRAFT = "sesso.draft.v1" }
}
