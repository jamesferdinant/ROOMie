package com.mediakraft.roomlights.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.ui.theme.BorderColor
import com.mediakraft.roomlights.ui.theme.TextSecondary

/**
 * The app's slider: a slim track that fills with the accent colour and a white knob with a
 * soft halo. Takes the same arguments as the Material slider it is built on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThinSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f
) {
    val accent = MaterialTheme.colorScheme.primary
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        thumb = {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .drawBehind {
                        drawCircle(
                            Brush.radialGradient(listOf(accent.copy(alpha = 0.45f), Color.Transparent), radius = size.width),
                            radius = size.width
                        )
                    }
                    .clip(CircleShape)
                    .background(Color.White)
            )
        },
        track = { state ->
            val span = state.valueRange.endInclusive - state.valueRange.start
            val fraction = if (span > 0f) ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f) else 0f
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
            ) {
                val radius = CornerRadius(size.height / 2f)
                drawRoundRect(Color(0x26FFFFFF), cornerRadius = radius)
                drawRoundRect(
                    brush = Brush.horizontalGradient(listOf(accent.copy(alpha = 0.55f), accent)),
                    size = Size(size.width * fraction, size.height),
                    cornerRadius = radius
                )
            }
        }
    )
}

/** The app's switch: a little smaller than Material's, glass when off, the accent colour with a white knob when on. */
@Composable
fun AppSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier.scale(0.86f),
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = TextSecondary,
            uncheckedTrackColor = Color(0x14FFFFFF),
            uncheckedBorderColor = BorderColor
        )
    )
}
