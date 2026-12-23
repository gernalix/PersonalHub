package com.gernalix.sostanze

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.ui.ModuleHistoryHost
import com.gernalix.sostanze.ui.SostanzeApp
import com.gernalix.sostanze.ui.theme.SostanzeTheme

class MainActivity : ComponentActivity() {
    private var hubRequest by mutableStateOf<HubRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        hubRequest = intent.toHubRequest(this)
        enableEdgeToEdge()
        setContent {
            val request = hubRequest
            SostanzeTheme {
                ModuleHistoryHost("substances", request) {
                    SostanzeApp(
                        initialSubstanceId = request?.substanceId,
                        initialIntakeId = request?.intakeId,
                        initialPrescriptionId = request?.prescriptionId,
                        initialEdit = request?.editIntake == true,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        hubRequest = intent.toHubRequest(this)
    }
}

private data class HubRequest(
    val uri: String,
    val substanceId: Long?,
    val intakeId: Long?,
    val prescriptionId: Long?,
    val editIntake: Boolean,
)

private fun Intent?.toHubRequest(context: Context): HubRequest? {
    val uri = this?.data
        ?.takeIf { it.scheme == "personalhub" && it.host == "module" && it.path == "/substances" }
        ?: return null
    val identities = CanonicalIdentityCapsule(context)
    fun localId(kind: String, canonicalId: String): Long? =
        identities.localKey("substances/$kind", canonicalId)?.toLongOrNull()

    val intakeId = uri.getQueryParameter("intakeId")?.let { localId("intake", it) }
    return HubRequest(
        uri = uri.toString(),
        substanceId = uri.getQueryParameter("substanceId")?.let { it.toLongOrNull() ?: localId("substance", it) },
        intakeId = intakeId,
        prescriptionId = uri.getQueryParameter("prescriptionId")?.let { it.toLongOrNull() ?: localId("prescription", it) },
        editIntake = intakeId != null && HubDeepLinkContract.isEditRequest(this),
    )
}
