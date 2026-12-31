package com.mediakraft.roomlights.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.bluetooth.ConnError
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.ui.theme.*

fun connErrorLabel(reason: ConnError): String = when (reason) {
    ConnError.NO_PERMISSION -> "Permission needed"
    ConnError.BT_OFF -> "Bluetooth is off"
    ConnError.NOT_PAIRED -> "Not paired"
    ConnError.DEVICE_UNREACHABLE -> "Light unreachable"
    ConnError.TIMEOUT -> "Timed out"
    ConnError.NO_REPLY -> "No reply from light"
}

@Composable
fun ConnectionPill(
    connState: ConnState,
    link: String? = null,
    onClick: () -> Unit
) {
    // which way the light is reached: "Wi-Fi" or "Bluetooth" (not the "Wi-Fi / Bluetooth" of a search in progress)
    val via = link?.takeIf { it == "Wi-Fi" || it == "Bluetooth" }
    val (color, text) = when (connState) {
        is ConnState.Connecting -> Warning to "${via ?: "Light"}: connecting… (${connState.attempt})"
        is ConnState.Reconnecting -> Warning to "${via ?: "Light"}: connecting… (${connState.attempt})"
        is ConnState.Connected -> Warning to "${via ?: "Light"}: waiting for light…"
        is ConnState.Synced -> Success to (if (via != null) "$via connected" else "Connected")
        is ConnState.Demo -> DemoColor to "Demo"
        is ConnState.Error -> ErrorColor to connErrorLabel(connState.reason)
        is ConnState.Disconnected -> TextMuted to "Disconnected"
        is ConnState.Updating -> InfoColor to "Updating"
    }

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(GlassColor)
            .border(1.dp, BorderColor, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        // the dot has a soft halo in its own colour
        Box(
            modifier = Modifier
                .size(9.dp)
                .drawBehind {
                    drawCircle(
                        Brush.radialGradient(listOf(color.copy(alpha = 0.55f), Color.Transparent), radius = size.width * 1.6f),
                        radius = size.width * 1.6f
                    )
                    drawCircle(color)
                }
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = TextPrimary
        )
    }
}
