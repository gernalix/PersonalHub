package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class WorkflowyHttpError(val code: Int, val retryAt: Long? = null) : IOException("Workflowy API returned HTTP $code")

internal fun workflowyRetryAt(code: Int, retryAfter: String?, now: Long): Long? {
    if (code != 429 && code != 503) return null
    val value = retryAfter?.trim().orEmpty()
    val seconds = value.toLongOrNull()?.takeIf { it in 0L..(Long.MAX_VALUE - now) / 1000 }
    val date = if (seconds != null) now + seconds * 1000 else runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()
    return date?.takeIf { it > now } ?: now + 60_000
}

data class WorkflowyProjectionNode(
    val id: String, val name: String, val note: String, val mirrorOrigin: String?, val completed: Boolean = false,
)

/** Restricted operations for the PH-owned projection; reuses the device's encrypted API key. */
class WorkflowyProjectionTransport(private val context: Context) {
    private fun valid(id: String): String = id.also { require(WorkflowyLinkPolicy.isFullId(it)) }
    internal fun node(obj: JSONObject): WorkflowyProjectionNode {
        val mirror = obj.optJSONObject("data")?.optJSONObject("mirror") ?: obj.optJSONObject("mirror")
        return WorkflowyProjectionNode(
            valid(obj.getString("id")), if (obj.isNull("name")) "" else obj.getString("name"),
            if (obj.isNull("note")) "" else obj.getString("note"),
            mirror?.takeUnless { it.isNull("origin_id") }?.getString("origin_id")?.let(::valid),
            obj.optBoolean("completed"),
        )
    }

    fun dayId(day: String): String? {
        require(LocalDate.parse(day).toString() == day)
        val raw = try {
            WorkflowyApiClient.request(context, "GET", day)
        } catch (e: WorkflowyHttpError) {
            if (e.code == 404) return null else throw e
        }
        return valid(JSONObject(raw).getJSONObject("node").getString("id"))
    }
    fun children(parent: String): List<WorkflowyProjectionNode> {
        require(parent == "None" || WorkflowyLinkPolicy.isFullId(parent) || Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(parent))
        val raw = try {
            WorkflowyApiClient.request(context, "GET", query = "?parent_id=" + URLEncoder.encode(parent, "UTF-8"))
        } catch (e: WorkflowyHttpError) {
            if (e.code == 404 && parent.length == 10) return emptyList() else throw e
        }
        return orderedChildren(raw)
    }

    /** The REST array may keep insertion order after a native move. Workflowy
     * displays siblings by priority, including completed locations. */
    internal fun orderedChildren(raw: String): List<WorkflowyProjectionNode> {
        val array = JSONObject(raw).getJSONArray("nodes")
        return (0 until array.length()).map { array.getJSONObject(it) }
            .sortedBy { it.optDouble("priority", 0.0) }.map(::node)
    }
    fun create(parent: String, name: String, note: String): WorkflowyProjectionNode {
        require(parent == "None" || WorkflowyLinkPolicy.isFullId(parent) || Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(parent))
        val body = JSONObject().put("parent_id", parent).put("name", name).put("note", note).put("position", "bottom")
        val id = WorkflowyApiClient.parseCreatedNodeId(WorkflowyApiClient.request(context, "POST", body = body.toString()))
        return WorkflowyProjectionNode(id, name, note, null)
    }
    fun update(id: String, name: String, note: String) {
        val body = JSONObject().put("name", name).put("note", note)
        WorkflowyApiClient.request(context, "POST", valid(id), body.toString())
    }
    fun mirror(origin: String, parent: String): String {
        val body = JSONObject().put("parent_id", valid(parent)).put("position", "bottom")
        val raw = WorkflowyApiClient.request(context, "POST", valid(origin), body.toString(), suffix = "/mirror")
        check(JSONObject(raw).getString("origin_id") == origin)
        return WorkflowyApiClient.parseCreatedNodeId(raw).also { check(it != origin) }
    }
    fun move(id: String, parent: String, position: Int) {
        require(position >= 0)
        val body = JSONObject().put("parent_id", valid(parent)).put("position", position)
        WorkflowyApiClient.request(context, "POST", valid(id), body.toString(), suffix = "/move")
    }
    fun complete(id: String) {
        WorkflowyApiClient.request(context, "POST", valid(id), "{}", suffix = "/complete")
    }
    fun removeMirror(id: String) {
        try { WorkflowyApiClient.request(context, "DELETE", valid(id), suffix = "/mirror") }
        catch (error: WorkflowyHttpError) { if (error.code != 404) throw error }
    }
}
