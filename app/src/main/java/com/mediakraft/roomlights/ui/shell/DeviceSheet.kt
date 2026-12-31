package com.mediakraft.roomlights.ui.shell

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.bluetooth.ConnError
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.TransportInfo
import com.mediakraft.roomlights.data.TransportMode

/** Connection details, opened by tapping the connection pill. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceSheet(
    connState: ConnState,
    info: TransportInfo?,
    mode: TransportMode?,
    lastError: String?,
    onRetry: () -> Unit,
    onGrantPermission: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onUseBluetooth: () -> Unit,
    onUseDemo: () -> Unit,
    onDismiss: () -> Unit,
    lights: List<Pair<String, String>> = emptyList(),
    onPickLight: (String, String) -> Unit = { _, _ -> }
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Connection", style = MaterialTheme.typography.titleLarge)

            val status = when (connState) {
                is ConnState.Connecting -> "Connecting… (attempt ${connState.attempt})"
                is ConnState.Reconnecting -> "Connection failed, retrying… (attempt ${connState.attempt})"
                is ConnState.Connected -> "Connected · waiting for the light to answer"
                is ConnState.Synced -> "Connected"
                is ConnState.Demo -> "Demo mode: a simulated light, nothing is sent over Bluetooth"
                is ConnState.Error -> connErrorLabel(connState.reason)
                is ConnState.Disconnected -> "Disconnected"
                is ConnState.Updating -> "Updating firmware"
            }
            Text(status, style = MaterialTheme.typography.bodyLarge)

            val detail = when (connState) {
                is ConnState.Error -> connState.detail
                is ConnState.Reconnecting -> connState.lastError
                else -> null
            }
            if (!detail.isNullOrBlank()) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            } else if (!lastError.isNullOrBlank() && connState !is ConnState.Synced && connState !is ConnState.Demo) {
                Text("Last error: $lastError", style = MaterialTheme.typography.bodyMedium)
            }

            if (info?.deviceName != null && mode == TransportMode.BLUETOOTH) {
                Text("Device: ${info.deviceName} ${info.deviceMac ?: ""}", style = MaterialTheme.typography.bodyMedium)
            }

            // more than one light paired (e.g. a test board): pick the one to talk to
            if (lights.size > 1) {
                Text("Lights paired with this phone", style = MaterialTheme.typography.titleSmall)
                lights.forEach { (mac, name) ->
                    val current = mac.equals(info?.deviceMac, ignoreCase = true)
                    OutlinedButton(
                        onClick = { onPickLight(mac, name); onDismiss() },
                        enabled = !current,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (current) "$name  $mac  (this one)" else "$name  $mac") }
                }
            }

            val reason = (connState as? ConnState.Error)?.reason
            when (reason) {
                ConnError.NO_PERMISSION -> Button(
                    onClick = { onGrantPermission(); onDismiss() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Allow Bluetooth access") }
                ConnError.BT_OFF -> Button(
                    onClick = { onEnableBluetooth(); onDismiss() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Turn Bluetooth on") }
                else -> {}
            }

            if (mode != null) {
                Button(
                    onClick = { onRetry(); onDismiss() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Retry") }
            }

            if (mode != TransportMode.BLUETOOTH) {
                OutlinedButton(
                    onClick = { onUseBluetooth(); onDismiss() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Use Bluetooth") }
            }
            if (mode != TransportMode.DEMO) {
                OutlinedButton(
                    onClick = { onUseDemo(); onDismiss() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Use demo mode") }
            }
        }
    }
}
