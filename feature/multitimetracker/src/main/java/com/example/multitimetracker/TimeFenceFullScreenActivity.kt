package com.example.multitimetracker

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.example.multitimetracker.capsules.now.ui.RandomTimerResultDialog
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.multitimetracker.ui.theme.MultiTimeTrackerTheme

class TimeFenceFullScreenActivity : ComponentActivity() {

    private fun closeAlert() {
        TimeFenceNotifier.acknowledgeTimedSession(this, intent)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val link = intent.getStringExtra(EXTRA_LINK_URI)?.toUri()
        var opened = false
        val active = TimeFenceNotifier.withActivePublication(this, intent) {
            if (link != null) {
                val external = Intent(Intent.ACTION_VIEW, link)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .setPackage(intent.getStringExtra(EXTRA_LINK_PACKAGE))
                opened = runCatching { startActivity(external) }.isSuccess
            }
            opened
        }
        if (!active || opened) {
            finish()
            return
        }

        if (intent.hasExtra(EXTRA_RANDOM_DEADLINE)) {
            if (!DatabaseStartupGate.blockIfNotReady(this)) showRandomQuestion()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
            .ifBlank { getString(R.string.time_fence_fallback_title) }
        val message = intent.getStringExtra(EXTRA_MESSAGE).orEmpty()

        setContent {
            MultiTimeTrackerTheme {
                FullScreenReminder(title = title, message = message, onClose = ::closeAlert)
            }
        }
    }

    // Use Timer's own input dialog on top of the current task. Do not clear an
    // editor in another module or depend on the tab currently selected in Timer.
    private fun showRandomQuestion() {
        val profile = requireNotNull(intent.getStringExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID))
        val question = RandomTimerQuestion(
            intent.getLongExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, -1L),
            intent.getLongExtra(EXTRA_RANDOM_DEADLINE, -1L),
        )
        val app = applicationContext
        lifecycleScope.launch {
            val row = withContext(Dispatchers.IO) { question.resolve(app, profile) }
            if (row == null) {
                closeAlert()
                return@launch
            }
            if (!TimeFenceNotifier.withActivePublication(app, intent) { false }) {
                finish()
                return@launch
            }
            var closing = false
            fun complete(confirmed: Boolean) {
                if (closing) return
                closing = true
                lifecycleScope.launch {
                    if (TimeFenceNotifier.withActivePublication(app, intent) { false }) {
                        withContext(Dispatchers.IO) {
                            question.resolve(app, profile) { current ->
                                if (confirmed) RandomTimerStore.markAnswered(app, current.id)
                                else RandomTimerStore.dismissResult(app, current)
                            }
                        }
                    }
                    closeAlert()
                }
            }
            setContent {
                MultiTimeTrackerTheme {
                    RandomTimerResultDialog(
                        session = row,
                        onDismiss = { complete(false) },
                        onSubmit = { complete(true) },
                        focusMinutes = true,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing && !TimeFenceNotifier.withActivePublication(this, intent) { false }) finish()
    }

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"
        internal const val EXTRA_RANDOM_DEADLINE = "extra_random_timer_deadline"
        internal const val EXTRA_LINK_URI = "extra_link_uri"
        internal const val EXTRA_LINK_PACKAGE = "extra_link_package"
    }
}

@Composable
private fun FullScreenReminder(title: String, message: String, onClose: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(message, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = onClose) { Text(stringResource(R.string.chiudi)) }
                Button(onClick = onClose) { Text(stringResource(R.string.ok)) }
            }
        }
    }
}
