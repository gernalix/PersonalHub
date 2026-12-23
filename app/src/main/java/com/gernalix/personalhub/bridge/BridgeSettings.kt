package com.gernalix.personalhub.bridge

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.gernalix.personalhub.R
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.ui.HubOutlinedTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BridgeSettings() {
    val context = LocalContext.current.applicationContext
    val profile = remember { DatabaseProfiles.active(context) }
    val scope = rememberCoroutineScope()
    var grant by remember { mutableStateOf(runCatching { BridgeAuthorization.current(context) }.getOrNull()) }
    var encoded by remember { mutableStateOf(BridgeAuthorization.stagedFor(profile.id).orEmpty()) }
    var write by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }

    fun save(updater: suspend () -> BridgeGrant?) {
        busy = true
        error = false
        scope.launch {
            try {
                grant = withContext(Dispatchers.IO) { updater() }
                encoded = ""
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }

    Text(stringResource(R.string.data_bridge_scope, profile.name))
    val active = grant
    if (active == null) {
        Text(stringResource(R.string.data_bridge_disabled))
        HubOutlinedTextField(
            value = encoded,
            onValueChange = { if (it.length <= 160) encoded = it },
            label = { Text(stringResource(R.string.data_bridge_public_key)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !busy,
        )
        val key = remember(encoded) { runCatching { BridgeProtocol.publicKey(encoded.trim()) }.getOrNull() }
        if (key != null) Text(stringResource(R.string.data_bridge_fingerprint, BridgeProtocol.head(key.encoded)))
        BridgeWritePermission(checked = write, enabled = !busy) { write = it }
        Button(enabled = key != null && !busy, onClick = {
            val publicKey = encoded.trim()
            val allowWrite = write
            save { BridgeAuthorization.authorize(context, publicKey, allowWrite) }
        }) { Text(stringResource(R.string.data_bridge_authorize)) }
    } else {
        Text(stringResource(R.string.data_bridge_fingerprint, BridgeProtocol.head(active.key.encoded)))
        if (active.profile == profile.id) {
            Text(stringResource(R.string.data_bridge_enabled))
            BridgeWritePermission(checked = active.write, enabled = !busy) { value ->
                save { BridgeAuthorization.changeWrite(context, value) }
            }
        } else {
            Text(stringResource(R.string.data_bridge_other_profile))
        }
        OutlinedButton(enabled = !busy, onClick = {
            save {
                BridgeAuthorization.revoke(context)
                null
            }
        }) { Text(stringResource(R.string.data_bridge_revoke)) }
    }
    if (error) Text(stringResource(R.string.data_bridge_settings_error))
}

@Composable
private fun BridgeWritePermission(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(stringResource(R.string.data_bridge_allow_write))
    }
}
