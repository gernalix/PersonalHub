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

    override fun onResume() {
        super.onResume()
        if (!isFinishing && !TimeFenceNotifier.withActivePublication(this, intent) { false }) finish()
    }

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"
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
