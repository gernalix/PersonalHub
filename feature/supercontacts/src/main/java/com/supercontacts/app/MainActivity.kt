package com.supercontacts.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.ui.ModuleHistoryHost
import com.supercontacts.app.ui.app.CallOverlaySignal
import com.supercontacts.app.ui.app.SuperContactsApp
import com.supercontacts.app.hub.loadPeopleValues
import com.gernalix.personalhub.core.hubcontext.HubValueHost
import com.supercontacts.app.ui.theme.SuperContactsTheme

class MainActivity : ComponentActivity() {
    private var latestIntent by mutableStateOf<Intent?>(null)
    private var callOverlaySignal by mutableStateOf<CallOverlaySignal?>(null)
    private var callSignalSequence = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        latestIntent = intent
        handleCallOverlayIntent(intent)
        enableEdgeToEdge()
        setContent {
            SuperContactsTheme {
                ModuleHistoryHost("people", latestIntent?.dataString) {
                    HubValueHost(load = { loadPeopleValues(it) }) {
                        SuperContactsApp(
                            launchIntent = latestIntent,
                            callOverlaySignal = callOverlaySignal,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        latestIntent = intent
        handleCallOverlayIntent(intent)
    }

    private fun handleCallOverlayIntent(intent: Intent?) {
        if (intent?.action != CallStateReceiver.ACTION_CALL_OVERLAY) return
        callOverlaySignal = CallOverlaySignal(
            sequence = ++callSignalSequence,
            phoneNumber = intent.getStringExtra(CallStateReceiver.EXTRA_PHONE_NUMBER),
        )
    }
}
