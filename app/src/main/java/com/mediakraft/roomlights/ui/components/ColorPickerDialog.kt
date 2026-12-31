package com.mediakraft.roomlights.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.toInt

/**
 * Colour picker for one colour of a mood: the [ColorMixer] bars, a hex field and the quick
 * swatches. [onChange] gets every colour (0xRRGGBB) while it is being mixed, so a preview
 * can follow; "Done" keeps the last one and [onCancel] is for putting the old colour back.
 */
@Composable
fun ColorPickerDialog(
    title: String,
    initial: Int,
    onChange: (Int) -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit
) {
    var current by remember { mutableIntStateOf(initial and 0xFFFFFF) }
    var hex by remember { mutableStateOf("%06X".format(initial and 0xFFFFFF)) }

    fun set(rgb: Int, fromHexField: Boolean = false) {
        current = rgb
        if (!fromHexField) hex = "%06X".format(rgb)
        onChange(rgb)
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ColorMixer(color = current, onChange = { set(it) }, showShade = true)

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF000000.toInt() or current))
                            .border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    )
                    OutlinedTextField(
                        value = hex,
                        onValueChange = { text ->
                            hex = text.uppercase().filter { it in "0123456789ABCDEF" }.take(6)
                            if (hex.length == 6) set(hex.toInt(16), fromHexField = true)
                        },
                        label = { Text("Hex") },
                        prefix = { Text("#") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                StripPresetColors.chunked(6).forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        row.forEach { rgb ->
                            Swatch(color = Color(rgb.r, rgb.g, rgb.b), isActive = current == rgb.toInt()) { set(rgb.toInt()) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}
