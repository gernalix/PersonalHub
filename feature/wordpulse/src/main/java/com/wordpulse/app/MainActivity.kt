package com.wordpulse.app

import android.content.Intent
import android.os.Bundle
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wordpulse.app.data.SystemTimeProvider
import com.wordpulse.app.data.HealthConnectSleepSource
import com.wordpulse.app.ui.WordPulseRoute
import com.wordpulse.app.ui.WordPulseTheme
import com.wordpulse.app.ui.WordPulseViewModel
import com.wordpulse.app.ui.WordPulseViewModelFactory

class MainActivity : ComponentActivity() {
    private var hubRequest by mutableStateOf<String?>(null)
    private var hubSessionId by mutableStateOf<String?>(null)
    private var hubEdit by mutableStateOf(false)
    private val viewModel: WordPulseViewModel by viewModels {
        WordPulseViewModelFactory(
            repository = WordPulseRuntime.repository(applicationContext),
            timeProvider = SystemTimeProvider,
            sleepContextSource = HealthConnectSleepSource(applicationContext),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        hubRequest = intent?.dataString
        hubSessionId = intent.hubSessionId()
        hubEdit = com.gernalix.personalhub.contracts.database.HubDeepLinkContract.isEditRequest(intent)
        enableEdgeToEdge()
        setContent {
            WordPulseTheme {
                com.gernalix.personalhub.core.ui.ModuleHistoryHost("wordpulse", "$hubSessionId:$hubRequest") { WordPulseRoute(viewModel = viewModel, initialSessionId = hubSessionId, initialEdit = hubEdit) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        hubRequest = intent?.dataString
        hubSessionId = intent.hubSessionId()
        hubEdit = com.gernalix.personalhub.contracts.database.HubDeepLinkContract.isEditRequest(intent)
    }
}

private fun Intent?.hubSessionId(): String? = this?.data
    ?.takeIf { it.scheme == "personalhub" && it.host == "module" && it.path == "/wordpulse" }
    ?.getQueryParameter("sessionId")?.takeIf(String::isNotBlank)
