package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

internal class WorkflowyHttpError(val code: Int) : IOException("Workflowy API returned HTTP $code")

data class WorkflowyProjectionNode(val id: String, val name: String, val note: String, val mirrorOrigin: String?)

/** Restricted operations for the PH-owned projection; reuses the device's encrypted API key. */
class WorkflowyProjectionTransport(private val context: Context) {
    private fun valid(id: String): String = id.also { require(WorkflowyLinkPolicy.isFullId(it)) }
    private fun node(obj: JSONObject): WorkflowyProjectionNode = WorkflowyProjectionNode(
        valid(obj.getString("id")), obj.optString("name"), obj.optString("note"),
        obj.optJSONObject("data")?.optJSONObject("mirror")?.optString("origin_id")?.takeIf { it.isNotBlank() },
    )
    fun children(parent: String): List<WorkflowyProjectionNode> {
        require(parent == "None" || WorkflowyLinkPolicy.isFullId(parent) || Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(parent))
        val raw = try {
            WorkflowyApiClient.request(context, "GET", query = "?parent_id=" + URLEncoder.encode(parent, "UTF-8"))
        } catch (e: WorkflowyHttpError) {
            if (e.code == 404 && parent.length == 10) return emptyList() else throw e
        }
        val array = JSONObject(raw).getJSONArray("nodes")
        return (0 until array.length()).map { node(array.getJSONObject(it)) }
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
        return WorkflowyApiClient.parseCreatedNodeId(WorkflowyApiClient.request(context, "POST", valid(origin), body.toString(), suffix = "/mirror"))
    }
    fun removeMirror(id: String) {
        try { WorkflowyApiClient.request(context, "DELETE", valid(id), suffix = "/mirror") }
        catch (error: WorkflowyHttpError) { if (error.code != 404) throw error }
    }
}
