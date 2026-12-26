package com.gernalix.common.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.common.storage.Profile
import com.gernalix.common.storage.ProfileList
import com.gernalix.common.storage.ProfileStore

private enum class Edit { NEW, COPY, RENAME, SWITCH, REMOVE, UNDO }
private data class Request(val action: Edit, val target: Profile)

@Composable
internal fun Profiles(list: ProfileList, model: SettingsModel, busy: Boolean) {
    var request by remember(list) { mutableStateOf<Request?>(null) }
    val dismiss = { request = null }
    Detail(stringResource(R.string.profile_note))
    if (list.canUndoReplacement) Action(R.string.undo_title, !busy) { request = Request(Edit.UNDO, list.active) }
    list.all.sortedByDescending { it == list.active }.forEach { profile ->
        val active = profile == list.active
        Panel(highlight = active) {
            if (active) Text(stringResource(R.string.active), style = MaterialTheme.typography.labelLarge)
            Text(profile.name, style = MaterialTheme.typography.titleLarge)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ request = Request(Edit.RENAME, profile) }, enabled = !busy) {
                    Text(stringResource(R.string.rename))
                }
                if (!active) {
                    TextButton({ request = Request(Edit.SWITCH, profile) }, enabled = !busy) {
                        Text(stringResource(R.string.switch_profile))
                    }
                    TextButton({ request = Request(Edit.REMOVE, profile) }, enabled = !busy) {
                        Text(stringResource(R.string.remove), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    val available = !busy && list.all.size < ProfileStore.MAX_PROFILES
    Action(R.string.new_profile, available, primary = true) { request = Request(Edit.NEW, list.active) }
    Action(R.string.clone, available) { request = Request(Edit.COPY, list.active) }
    val (action, target) = request ?: return
    when (action) {
        Edit.NEW, Edit.COPY, Edit.RENAME -> {
            val rename = action == Edit.RENAME
            val copy = action == Edit.COPY
            Prompt(
                title = when {
                    rename -> stringResource(R.string.rename_title, target.name)
                    copy -> stringResource(R.string.clone_title, target.name)
                    else -> stringResource(R.string.create_empty)
                },
                label = R.string.profile_name,
                action = if (rename) R.string.rename else if (copy) R.string.copy else R.string.create,
                dismiss = dismiss,
                initial = if (rename) target.name else "",
                error = R.string.profile_problem,
                valid = { name -> Profile.validName(name) && list.all.none {
                    !(rename && it == target) && name.lowercase() == it.name.lowercase()
                } },
            ) { name ->
                model.execute(R.string.profile_saved) {
                    check(profiles.profiles() == list)
                    if (rename) profiles.rename(target.id, name) else profiles.create(name, cloneActive = copy)
                }
            }
        }
        Edit.SWITCH -> Confirm(stringResource(R.string.switch_title, target.name), stringResource(R.string.switch_text),
            R.string.switch_profile, dismiss) {
            model.execute(R.string.profile_switched) { profiles.switchTo(target.id) }
        }
        Edit.REMOVE -> Confirm(stringResource(R.string.remove_title, target.name), stringResource(R.string.remove_text),
            R.string.remove, dismiss) {
            model.execute(R.string.profile_removed) {
                check(profiles.profiles() == list)
                profiles.removeInactive(target.id)
            }
        }
        Edit.UNDO -> Confirm(stringResource(R.string.undo_title), stringResource(R.string.undo_text),
            R.string.undo_action, dismiss) {
            model.execute(R.string.undo_success) { profiles.undoReplacement() }
        }
    }
}
