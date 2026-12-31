package com.mediakraft.roomlights.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.protocol.Rgb

val StripPresetColors = listOf(
    Rgb(255, 0, 0), Rgb(255, 90, 0), Rgb(255, 180, 0), Rgb(255, 255, 0), Rgb(120, 255, 0), Rgb(0, 255, 0),
    Rgb(0, 255, 140), Rgb(0, 255, 255), Rgb(0, 120, 255), Rgb(0, 0, 255), Rgb(130, 0, 255), Rgb(255, 0, 200),
    Rgb(255, 120, 50), Rgb(255, 170, 90), Rgb(255, 235, 210), Rgb(255, 255, 255), Rgb(180, 220, 255), Rgb(30, 0, 80)
)

/**
 * The small dot that shows a strip's own colour and opens [StripColorDialog].
 * A strip that follows its zone shows a hollow dot.
 */
@Composable
fun StripColorDot(own: Rgb?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(own?.let { Color(it.r, it.g, it.b) } ?: Color.Transparent)
            .border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .clickable(onClick = onClick)
    )
}

/**
 * Picks one strip's own colour. [onPick] is called with the colour, or with null when the strip
 * should show the colour of its zone again; the dialog stays open so the result can be seen on the strip.
 */
@Composable
fun StripColorDialog(
    label: String,
    zoneName: String,
    current: Rgb?,
    onPick: (Rgb?) -> Unit,
    onDismiss: () -> Unit
) {
    var r by remember { mutableStateOf((current?.r ?: 255).toFloat()) }
    var g by remember { mutableStateOf((current?.g ?: 255).toFloat()) }
    var b by remember { mutableStateOf((current?.b ?: 255).toFloat()) }
    var own by remember { mutableStateOf(current != null) }

    fun pick(rgb: Rgb) {
        r = rgb.r.toFloat(); g = rgb.g.toFloat(); b = rgb.b.toFloat()
        own = true
        onPick(rgb)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$label colour") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (own) "This strip has its own colour." else "This strip follows the $zoneName colour.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                StripPresetColors.chunked(6).forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        row.forEach { rgb ->
                            val active = own && rgb.r == r.toInt() && rgb.g == g.toInt() && rgb.b == b.toInt()
                            Swatch(color = Color(rgb.r, rgb.g, rgb.b), isActive = active) { pick(rgb) }
                        }
                    }
                }
                // sent when the finger lifts, so the light is not flooded while dragging
                listOf(Triple("R", r) { v: Float -> r = v }, Triple("G", g) { v: Float -> g = v }, Triple("B", b) { v: Float -> b = v })
                    .forEach { (name, value, set) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(name, modifier = Modifier.width(20.dp))
                            ThinSlider(
                                value = value,
                                onValueChange = set,
                                onValueChangeFinished = { pick(Rgb(r.toInt(), g.toInt(), b.toInt())) },
                                valueRange = 0f..255f,
                                modifier = Modifier.weight(1f)
                            )
                            Text("${value.toInt()}", modifier = Modifier.width(36.dp))
                        }
                    }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            TextButton(
                onClick = {
                    own = false
                    onPick(null)
                },
                enabled = own
            ) { Text("Follow $zoneName") }
        }
    )
}
