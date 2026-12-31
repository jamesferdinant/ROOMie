package com.mediakraft.roomlights.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.ui.theme.BorderColor
import com.mediakraft.roomlights.ui.theme.GlassColor
import com.mediakraft.roomlights.ui.theme.TextSecondary

/** The power button: a glass disc that lights up in [accentColor], with a halo around it, while on. */
@Composable
fun PowerRing(
    isOn: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    val glow by animateFloatAsState(if (isOn) 1f else 0f, tween(600), label = "glow")
    val ring by animateColorAsState(if (isOn) accentColor else BorderColor, tween(600), label = "ring")
    val icon by animateColorAsState(if (isOn) Color.White else TextSecondary, tween(600), label = "icon")

    Box(
        modifier = Modifier
            .size(132.dp)
            .drawBehind {
                if (glow > 0f) {
                    drawCircle(
                        Brush.radialGradient(
                            listOf(accentColor.copy(alpha = 0.45f * glow), accentColor.copy(alpha = 0.12f * glow), Color.Transparent)
                        )
                    )
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(92.dp)
                .clip(CircleShape)
                .background(Brush.verticalGradient(listOf(accentColor.copy(alpha = 0.10f + 0.30f * glow), GlassColor)))
                .border(1.5.dp, ring, CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.PowerSettingsNew,
                contentDescription = "Power",
                tint = icon,
                modifier = Modifier.size(34.dp)
            )
        }
    }
}
