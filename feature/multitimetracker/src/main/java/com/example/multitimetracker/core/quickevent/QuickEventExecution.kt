package com.example.multitimetracker.core.quickevent

import android.util.Log
import com.example.multitimetracker.model.QuickEventDefaults
import com.example.multitimetracker.model.QuickEventFieldDefinition
import org.json.JSONArray
import org.json.JSONObject

sealed class QuickEventTarget {
    data class Template(val templateId: Long) : QuickEventTarget()
    data class Macro(val macroId: Long) : QuickEventTarget()
}

sealed class QuickEventExecutionResult {
    data class Executed(val title: String, val entryIds: List<Long>) : QuickEventExecutionResult()
    data class NeedsInput(val target: QuickEventTarget) : QuickEventExecutionResult()
    data class Unavailable(val reason: Reason) : QuickEventExecutionResult() {
        enum class Reason { MISSING, ARCHIVED_OR_DELETED, EMPTY_MACRO, ACTION_MISSING }
    }
}

class QuickEventExecutor(
    private val core: QuickEventCore,
    private val audit: (action: String, entityType: String, entityId: Long, summary: String, payload: JSONObject) -> Unit,
    private val afterSuccessfulWrite: () -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    fun execute(target: QuickEventTarget, timestampMs: Long = nowMs()): QuickEventExecutionResult =
        when (target) {
            is QuickEventTarget.Template -> executeTemplate(target.templateId, timestampMs)
            is QuickEventTarget.Macro -> executeMacro(target.macroId, timestampMs)
        }

    internal fun executeCustomMacro(
        macroId: Long,
        timestampMs: Long,
        entries: List<QuickEventEntryDraft>,
    ): QuickEventExecutionResult = executeMacro(macroId, timestampMs, entries)

    private fun executeTemplate(templateId: Long, timestampMs: Long): QuickEventExecutionResult {
        val template = core.readTemplateById(templateId)
            ?: return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.MISSING)
        if (template.deletedAtMs != null || template.isArchived) {
            return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.ARCHIVED_OR_DELETED)
        }
        val fields = core.readFieldDefinitionsForTemplate(templateId)
        if (QuickEventDefaults.requiredFieldsMissingDefaults(fields)) {
            return QuickEventExecutionResult.NeedsInput(QuickEventTarget.Template(templateId))
        }
        val entry = draft(templateId, template.title, template.tagIds, fields)
        val entryId = writeAndConfirm(null, timestampMs, listOf(entry)).single()
        recordAudit(entry, null, timestampMs, entryId)
        afterCommit("post-write update", afterSuccessfulWrite)
        return QuickEventExecutionResult.Executed(template.title, listOf(entryId))
    }

    private fun executeMacro(
        macroId: Long,
        timestampMs: Long,
        customEntries: List<QuickEventEntryDraft>? = null,
    ): QuickEventExecutionResult {
        val macro = core.readMacroById(macroId)
            ?: return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.MISSING)
        if (macro.deletedAtMs != null || macro.isArchived) {
            return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.ARCHIVED_OR_DELETED)
        }
        val actions = core.readMacroActionsForMacro(macroId).sortedBy { it.displayOrder }
        if (actions.isEmpty()) {
            return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.EMPTY_MACRO)
        }
        val templateIds = actions.map { it.templateId }.toSet()
        val templatesById = core.readTemplatesByIds(templateIds).associateBy { it.id }
        if (actions.any { templatesById[it.templateId] == null }) {
            return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.ACTION_MISSING)
        }
        if (actions.any { action -> templatesById[action.templateId]?.let { it.deletedAtMs != null || it.isArchived } == true }) {
            return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.ARCHIVED_OR_DELETED)
        }
        if (customEntries != null && customEntries.map { it.templateId } != actions.map { it.templateId }) {
            return QuickEventExecutionResult.Unavailable(QuickEventExecutionResult.Unavailable.Reason.ACTION_MISSING)
        }
        val entries = customEntries ?: run {
            val fieldsByTemplate = core.readFieldDefinitionsForTemplates(templateIds).groupBy { it.templateId }
            if (actions.any { QuickEventDefaults.requiredFieldsMissingDefaults(fieldsByTemplate[it.templateId].orEmpty()) }) {
                return QuickEventExecutionResult.NeedsInput(QuickEventTarget.Macro(macroId))
            }
            actions.map { action ->
                val template = templatesById.getValue(action.templateId)
                draft(template.id, template.title, template.tagIds + macro.tagIds, fieldsByTemplate[template.id].orEmpty())
            }
        }
        val entryIds = writeAndConfirm(macroId, timestampMs, entries)
        entries.zip(entryIds).forEach { (entry, id) -> recordAudit(entry, macroId, timestampMs, id) }
        afterCommit("macro audit") {
            audit(
                "QUICK_EVENT_MACRO_RUN",
                "QUICK_EVENT_MACRO",
                macroId,
                macro.title.ifBlank { macroId.toString() },
                JSONObject().put("macroId", macroId).put("entries", entryIds.size).put("timestampMs", timestampMs),
            )
        }
        afterCommit("post-write update", afterSuccessfulWrite)
        return QuickEventExecutionResult.Executed(macro.title, entryIds)
    }

    /** A returned row ID alone is not evidence that the event is visible after commit. */
    private fun writeAndConfirm(
        macroId: Long?,
        timestampMs: Long,
        entries: List<QuickEventEntryDraft>,
    ): List<Long> {
        val ids = core.writeQuickEventEntries(macroId, timestampMs, entries)
        check(ids.isNotEmpty() && ids.size == entries.size && ids.toSet().size == ids.size && ids.all { it > 0 })
        ids.forEachIndexed { index, id ->
            val expected = entries[index]
            val saved = checkNotNull(core.readEntryById(id)) { "Quick event was not saved" }
            check(saved.id == id && saved.deletedAtMs == null && saved.templateId == expected.templateId &&
                saved.macroId == macroId && saved.timestampMs == timestampMs && saved.title == expected.title.trim() &&
                saved.tagIds == expected.tagIds.filter { it > 0 }.toSet()) { "Quick event did not match the request" }
        }
        return ids
    }

    private fun draft(
        templateId: Long,
        title: String,
        tagIds: Set<Long>,
        fields: List<QuickEventFieldDefinition>
    ): QuickEventEntryDraft = QuickEventEntryDraft(templateId, title, tagIds, QuickEventDefaults.defaultValuesFor(0L, fields))

    private fun recordAudit(entry: QuickEventEntryDraft, macroId: Long?, timestampMs: Long, entryId: Long) {
        afterCommit("entry audit") {
            audit(
                "QUICK_EVENT_ENTRY_CREATE",
                "QUICK_EVENT_ENTRY",
                entryId,
                entry.title.ifBlank { entryId.toString() },
                JSONObject()
                    .put("entryId", entryId)
                    .put("templateId", entry.templateId)
                    .put("macroId", macroId ?: JSONObject.NULL)
                    .put("timestampMs", timestampMs)
                    .put("tagIds", JSONArray(entry.tagIds.toList().sorted())),
            )
        }
    }

    private fun afterCommit(operation: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            Log.w("QuickEventExecutor", "Entries saved; $operation failed", error)
        }
    }
}
