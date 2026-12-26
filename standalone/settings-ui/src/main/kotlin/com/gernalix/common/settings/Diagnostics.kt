package com.gernalix.common.settings

import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import com.gernalix.common.backup.BackupProtectionMode

/** Allowlisted build and state information only. Never dump preferences or provider errors. */
@Composable
internal fun Diagnostics(data: SettingsSnapshot, model: SettingsModel, busy: Boolean) {
    val app = LocalContext.current.applicationContext as SettingsApplication
    val info = remember(app) { app.packageManager.getPackageInfo(app.packageName, 0) }
    val backup = data.backup
    fun flag(on: Boolean) = app.getString(if (on) R.string.on_label else R.string.off_label)
    val version = stringResource(R.string.version_label, info.versionName.orEmpty(), info.longVersionCode)
    val platform = stringResource(R.string.build_type, app.distribution, Build.VERSION.SDK_INT)
    val schema = stringResource(R.string.db_version, app.databaseVersion)
    val state = when {
        backup.folder == null -> R.string.backup_off
        backup.error != null -> requireNotNull(backup.error).message()
        backup.lastSuccessAtMs == null -> R.string.backup_needed
        else -> R.string.backup_ok
    }
    val source = BuildConfig.SOURCE_REVISION.ifBlank { app.getString(R.string.no_revision) }
    val summary = buildList {
        add(app.packageName)
        add(version)
        add(platform)
        if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) add(app.getString(R.string.build_debug))
        add(schema)
        add("")
        add(app.getString(R.string.diagnostic_revision))
        add(source)
        add("")
        add(app.getString(R.string.backup_state))
        add(app.getString(state))
        backup.error?.let { add(it.name) }
        if (backup.pending) add(app.getString(R.string.waiting_copy))
        if (backup.cleanupPending) add(app.getString(R.string.pending_cleanup))
        add(app.getString(R.string.protection) + " · " + flag(backup.choice.mode == BackupProtectionMode.ENCRYPTED))
        add(app.getString(R.string.monitoring_label) + " · " + flag(backup.monitoring))
    }
    Detail(stringResource(R.string.diagnostic_intro))
    Panel {
        SelectionContainer {
            Text(summary.joinToString("\n"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        }
    }
    Action(R.string.backup_recheck, !busy, onClick = model::refresh)
}
