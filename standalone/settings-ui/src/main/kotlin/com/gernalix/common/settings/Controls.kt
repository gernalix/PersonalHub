package com.gernalix.common.settings

import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun Heading(title: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp).semantics { heading() })
}

@Composable
internal fun Detail(text: String, warning: Boolean = false) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = if (warning) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Panel(highlight: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = if (highlight) colors.primaryContainer else colors.surfaceContainerLow,
        shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
internal fun Route(title: Int, detail: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Detail(detail)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun Toggle(title: String, value: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, enabled, Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Switch(checked = value, enabled = enabled, onCheckedChange = null)
    }
}

@Composable
internal fun Action(label: Int, enabled: Boolean = true, primary: Boolean = false, onClick: () -> Unit) {
    if (primary) Button(onClick, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(label)) }
    else OutlinedButton(onClick, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(label)) }
}

@Composable
internal fun Confirm(title: String, detail: String, action: Int, dismiss: () -> Unit, accept: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(detail, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton({ dismiss(); accept() }) { Text(stringResource(action)) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Sensitive fields are ephemeral, hidden in screenshots and never written to saved instance state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Prompt(
    title: String, label: Int, action: Int, dismiss: () -> Unit, initial: String = "",
    detail: String? = null, secret: Boolean = false, error: Int? = null,
    valid: (String) -> Boolean = { true }, accept: (String) -> Unit,
) {
    val field = remember { TextFieldState(initial) }
    val value = field.text
    val trimmed = value.toString().trim()
    val allowed = value.length <= 16384 && valid(trimmed)
    AlertDialog(
        properties = DialogProperties(securePolicy = if (secret) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            val view = LocalView.current
            SideEffect {
                val window = (view.parent as? DialogWindowProvider)?.window
                (window?.decorView ?: view.rootView).importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (detail != null) Detail(detail)
                if (secret) {
                    OutlinedSecureTextField(
                        state = field, modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(label)) },
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        isError = value.isNotEmpty() && !allowed,
                    )
                } else {
                    OutlinedTextField(
                        state = field, modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(label)) },
                        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
                        isError = value.isNotEmpty() && !allowed,
                    )
                }
                if (value.isNotEmpty() && !allowed && error != null) Detail(stringResource(error), warning = true)
            }
        },
        confirmButton = { TextButton({ field.clearText(); dismiss(); accept(trimmed) }, enabled = allowed) {
            Text(stringResource(action))
        } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
