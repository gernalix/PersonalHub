package com.wordpulse.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.State
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.wordpulse.app.R
import com.wordpulse.app.domain.CaptureTextValue
import com.wordpulse.app.domain.TypingAlert
import com.wordpulse.app.domain.TypingAlertAction
import com.wordpulse.app.domain.TypingAlertType
import kotlinx.coroutines.delay

@Composable
internal fun WordSaveFailure(word: String, remaining: Int, onRetry: () -> Unit, onDiscard: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(6.dp))
            .padding(12.dp),
    ) {
        Text(
            text = stringResource(R.string.word_save_failed, word),
            color = MaterialTheme.colorScheme.onErrorContainer,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (remaining > 0) {
            Text(stringResource(R.string.word_save_pending_others, remaining), color = MaterialTheme.colorScheme.onErrorContainer)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRetry) { Text(stringResource(R.string.word_save_retry)) }
            TextButton(onClick = onDiscard) { Text(stringResource(R.string.word_save_discard)) }
        }
    }
}

@Composable
internal fun WordCorrectionDraft(word: String, isCaptureFieldEmpty: State<Boolean>, onResume: () -> Unit, onDiscard: () -> Unit) {
    val canResume = isCaptureFieldEmpty.value
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
            .padding(12.dp),
    ) {
        Text(
            text = stringResource(R.string.word_edit_deferred, word),
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (!canResume) {
            Text(stringResource(R.string.word_edit_wait_for_empty), color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = canResume, onClick = onResume) { Text(stringResource(R.string.word_edit_resume)) }
            TextButton(onClick = onDiscard) { Text(stringResource(R.string.word_save_discard)) }
        }
    }
}

@Composable
internal fun CaptureInputField(
    bindCaptureField: ((CaptureTextValue) -> Unit) -> (() -> Unit),
    focusRequester: FocusRequester,
    onValueChange: (CaptureTextValue) -> Unit,
    onSubmit: () -> Unit,
    onPlaced: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = MaterialTheme.typography.displaySmall
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val hint = stringResource(R.string.capture_hint)
    AndroidView(
        factory = { context ->
            CaptureEditText(context).apply {
                background = null
                setPadding(16.dp.roundToPx(context), 10.dp.roundToPx(context), 16.dp.roundToPx(context), 10.dp.roundToPx(context))
                textSize = style.fontSize.value
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                post {
                    requestFocus()
                    (context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(this, 0)
                }
            }
        },
        update = { field ->
            field.onValueChange = onValueChange
            field.onSubmit = onSubmit
            field.bind(bindCaptureField)
            if (field.hint?.toString() != hint) {
                field.hint = android.text.SpannableString(hint).apply {
                    setSpan(android.text.style.AbsoluteSizeSpan(16, true), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (field.currentTextColor != color) field.setTextColor(color)
            if (field.currentHintTextColor != hintColor) field.setHintTextColor(hintColor)
        },
        onRelease = { field ->
            field.unbind()
            field.onValueChange = null
            field.onSubmit = null
        },
        modifier = modifier.fillMaxWidth()
            .heightIn(min = 76.dp)
            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp))
            .focusRequester(focusRequester)
            .onGloballyPositioned { onPlaced() }
            .testTag("word-input"),
    )
}

@Composable
internal fun TypingAlertHost(
    alert: TypingAlert?,
    onAction: (TypingAlertAction) -> Unit,
    onDismiss: (Long) -> Unit,
    restoreFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (alert == null) return

    LaunchedEffect(alert.id) {
        delay(alert.visibleDurationMs())
        onDismiss(alert.id)
    }

    val colors = alert.colors()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.container, RoundedCornerShape(6.dp))
            .padding(horizontal = 16.dp, vertical = if (alert.type == TypingAlertType.Success) 10.dp else 16.dp)
            .testTag("typing-alert-host"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .testTag("typing-alert-${alert.type.name}"),
            ) {
                Text(
                    text = alert.message,
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.content,
                    style = if (alert.type == TypingAlertType.Success) {
                        MaterialTheme.typography.bodyLarge
                    } else {
                        MaterialTheme.typography.titleLarge
                    },
                    fontWeight = if (alert.type == TypingAlertType.Success) {
                        FontWeight.Medium
                    } else {
                        FontWeight.Bold
                    },
                    maxLines = 3,
                )
            }
            if (alert.dismissible) {
                IconButton(
                    onClick = {
                        onDismiss(alert.id)
                        restoreFocus()
                    },
                    modifier = Modifier.testTag("typing-alert-dismiss"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.dismiss_alert),
                        tint = colors.content,
                    )
                }
            }
        }
        alert.action?.let { action ->
            Button(
                onClick = {
                    onAction(action)
                    restoreFocus()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.content,
                    contentColor = colors.container,
                ),
                modifier = Modifier.testTag("typing-alert-edit"),
            ) {
                Text(stringResource(R.string.edit_last_submission))
            }
        }
    }
}

private fun androidx.compose.ui.unit.Dp.roundToPx(context: android.content.Context): Int =
    (value * context.resources.displayMetrics.density).toInt()

private fun TypingAlert.visibleDurationMs(): Long =
    when (type) {
        TypingAlertType.Success -> 1_800L
        TypingAlertType.ModeratePerformanceDeviation -> 8_000L
        TypingAlertType.MarkedPerformanceDeviation -> 12_000L
        TypingAlertType.Duplicate -> 10_000L
        TypingAlertType.Error -> 12_000L
    }

private fun TypingAlert.colors(): AlertColors =
    when (type) {
        TypingAlertType.Success -> AlertColors(
            container = Color(0xFFE4F3E8),
            content = Color(0xFF164A2C),
        )
        TypingAlertType.ModeratePerformanceDeviation -> AlertColors(
            container = Color(0xFFFFDDB8),
            content = Color(0xFF4D2800),
        )
        TypingAlertType.MarkedPerformanceDeviation -> AlertColors(
            container = Color(0xFFFFDAD6),
            content = Color(0xFF690005),
        )
        TypingAlertType.Duplicate -> AlertColors(
            container = Color(0xFFFFE047),
            content = Color(0xFF2E2600),
        )
        TypingAlertType.Error -> AlertColors(
            container = Color(0xFFFFDAD6),
            content = Color(0xFF690005),
        )
    }

private data class AlertColors(
    val container: Color,
    val content: Color,
)
