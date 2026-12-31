package com.mediakraft.roomlights.ui.shell

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.ui.components.GlassCard
import com.mediakraft.roomlights.ui.components.SectionLabel
import com.mediakraft.roomlights.ui.theme.Warning

@Composable
fun OnboardingScreen(
    notPairedDetail: String?,
    isEmulator: Boolean,
    onOpenSettings: () -> Unit,
    onConnect: () -> Unit,
    onDemo: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start
    ) {
        SectionLabel("Room Lights")
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Connect\nyour light",
            style = MaterialTheme.typography.displayMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(24.dp))
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("1.  Power on the light controller", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "2.  Pair \"RoomLights-ESP32\" in your phone's Bluetooth settings",
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        }
        if (notPairedDetail != null) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = notPairedDetail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        }
        if (isEmulator) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "No Bluetooth on emulator — use demo mode",
                style = MaterialTheme.typography.bodyMedium,
                color = Warning
            )
        }
        Spacer(modifier = Modifier.height(28.dp))
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("I've paired it — connect")
        }
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("Open Bluetooth settings")
        }
        Spacer(modifier = Modifier.height(6.dp))
        TextButton(onClick = onDemo, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Try demo mode")
        }
    }
}
