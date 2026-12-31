package com.mediakraft.roomlights.ui.mood

import com.mediakraft.roomlights.ui.components.ThinSlider

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mediakraft.roomlights.data.MoodEffect
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.ui.components.ColorPickerDialog

private val TRANSITIONS = listOf(0, 500, 1000, 2000, 4000, 6000, 10000)

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** A 0-100 slider with a word at each end ("Slow" … "Fast"). */
@Composable
private fun EndsSlider(low: String, high: String, value: Int, onChange: (Int) -> Unit) {
    Column {
        ThinSlider(value = value.toFloat(), onValueChange = { onChange(it.toInt()) }, valueRange = 0f..100f)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(low, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(high, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Full-screen editor for one mood. The preview follows every change at once; nothing reaches
 * the light until "Try on the light" and nothing is stored until "Save".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MoodEditor(
    initial: MoodPreset,
    isNew: Boolean,
    leds: Int,
    onTry: (MoodPreset) -> Unit,
    onSave: (MoodPreset) -> Unit,
    onDismiss: () -> Unit
) {
    var preset by remember { mutableStateOf(initial) }
    var customTransition by remember { mutableStateOf(initial.transitionMs !in TRANSITIONS) }
    var customSeconds by remember { mutableStateOf((initial.transitionMs / 100 / 10.0).toString()) }
    /** Index of the colour the picker is open for; colors.size = a colour that is being added. */
    var picking by remember { mutableStateOf<Int?>(null) }

    val nameOk = preset.name.isNotBlank()
    val effect = preset.moodEffect
    val preview = rememberMoodPreview(preset, leds, blendMs = 300L)

    picking?.let { index ->
        // the colour is in the mood from the first moment, so the preview follows the mixer live
        val before = remember(index) { preset.colors }
        val adding = index >= before.size
        ColorPickerDialog(
            title = if (adding) "Add colour" else "Colour ${index + 1}",
            initial = before.getOrElse(index) { before.lastOrNull() ?: 0xFFFFFF },
            onChange = { rgb ->
                preset = preset.copy(
                    colors = if (adding) before + rgb else before.mapIndexed { i, c -> if (i == index) rgb else c }
                )
            },
            onDone = {
                if (adding && preset.colors.size == before.size) preset = preset.copy(colors = before + (before.lastOrNull() ?: 0xFFFFFF))
                picking = null
            },
            onCancel = {
                preset = preset.copy(colors = before)
                picking = null
            }
        )
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .moodAmbient(preview)
                    .systemBarsPadding()
                    .imePadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Text(
                        if (isNew) "New mood" else "Edit mood",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )
                    Button(onClick = { onSave(preset.copy(name = preset.name.trim())) }, enabled = nameOk) { Text("Save") }
                }

                // the preview stays in view while the settings scroll
                Column(modifier = Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MoodStrip(preview)
                    OutlinedButton(onClick = { onTry(preset) }, modifier = Modifier.fillMaxWidth()) { Text("Try on the light") }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = preset.name,
                        onValueChange = { preset = preset.copy(name = it.take(MoodPreset.MAX_NAME)) },
                        label = { Text("Preset name") },
                        singleLine = true,
                        isError = !nameOk,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Section("Colors") {
                        preset.colors.forEachIndexed { index, rgb ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFF000000.toInt() or rgb))
                                        .border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)
                                        .clickable { picking = index }
                                )
                                Text(
                                    "${MoodPreset.colorName(rgb)} · #${"%06X".format(rgb and 0xFFFFFF)}",
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { picking = index }
                                )
                                IconButton(
                                    onClick = { preset = preset.copy(colors = preset.colors.swapped(index, index - 1)) },
                                    enabled = index > 0
                                ) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move up") }
                                IconButton(
                                    onClick = { preset = preset.copy(colors = preset.colors.swapped(index, index + 1)) },
                                    enabled = index < preset.colors.size - 1
                                ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move down") }
                                IconButton(
                                    onClick = { preset = preset.copy(colors = preset.colors.filterIndexed { i, _ -> i != index }) },
                                    enabled = preset.colors.size > 1
                                ) { Icon(Icons.Default.Close, contentDescription = "Remove colour") }
                            }
                        }
                        if (preset.colors.size < MoodPreset.MAX_COLORS) {
                            OutlinedButton(onClick = { picking = preset.colors.size }) { Text("+ Add color") }
                        } else {
                            Text(
                                "A mood holds up to ${MoodPreset.MAX_COLORS} colours.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Section("Brightness · ${preset.brightness}%") {
                        EndsSlider("0%", "100%", preset.brightness) { preset = preset.copy(brightness = it) }
                    }

                    Section("Transition time") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TRANSITIONS.forEach { ms ->
                                FilterChip(
                                    selected = !customTransition && preset.transitionMs == ms,
                                    onClick = {
                                        customTransition = false
                                        preset = preset.copy(transitionMs = ms)
                                    },
                                    label = { Text(transitionLabel(ms)) }
                                )
                            }
                            FilterChip(
                                selected = customTransition,
                                onClick = { customTransition = true },
                                label = { Text("Custom") }
                            )
                        }
                        if (customTransition) {
                            OutlinedTextField(
                                value = customSeconds,
                                onValueChange = { text ->
                                    customSeconds = text.filter { it.isDigit() || it == '.' }.take(5)
                                    customSeconds.toDoubleOrNull()?.let { seconds ->
                                        preset = preset.copy(transitionMs = (seconds * 1000).toInt().coerceIn(0, MoodPreset.MAX_TRANSITION_MS))
                                    }
                                },
                                label = { Text("Seconds (0 to 60)") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Text(
                            "How long the light takes to blend from what it shows now to this mood.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Section("Effect") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MoodEffect.entries.forEach { e ->
                                FilterChip(
                                    selected = effect == e,
                                    onClick = { preset = preset.copy(effect = e.wire) },
                                    label = { Text(e.label) }
                                )
                            }
                        }
                    }

                    if (effect.usesSpeed) {
                        Section("Effect speed") {
                            EndsSlider("Slow", "Fast", preset.speed) { preset = preset.copy(speed = it) }
                        }
                    }

                    Section("Saturation · ${preset.saturation}%") {
                        EndsSlider("Pastel", "Vivid", preset.saturation) { preset = preset.copy(saturation = it) }
                    }
                }
            }
        }
    }
}

private fun <T> List<T>.swapped(a: Int, b: Int): List<T> {
    if (a !in indices || b !in indices) return this
    return toMutableList().also {
        val t = it[a]
        it[a] = it[b]
        it[b] = t
    }
}
