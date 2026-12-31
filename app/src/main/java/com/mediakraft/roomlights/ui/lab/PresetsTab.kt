package com.mediakraft.roomlights.ui.lab

import com.mediakraft.roomlights.ui.components.ThinSlider

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.data.DeskPreset
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.data.StripEffect
import com.mediakraft.roomlights.data.toInt
import com.mediakraft.roomlights.data.toRgb
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.protocol.StripInfo
import com.mediakraft.roomlights.protocol.Zone
import com.mediakraft.roomlights.ui.components.ConfirmDialog
import com.mediakraft.roomlights.ui.components.StripPresetColors
import com.mediakraft.roomlights.ui.components.Swatch
import com.mediakraft.roomlights.ui.theme.Warning
import kotlinx.coroutines.launch

private fun opaque(rgb: Int) = Color(0xFF000000.toInt() or rgb)

private fun effectName(id: Int) = Cmd.EFFECT_NAMES.getOrElse(id) { "static" }.replace('_', ' ')

/** One bar per desk strip: a solid bar for a strip with its own colour, the effect's colours otherwise. */
@Composable
private fun PresetBars(preset: DeskPreset, deskStrips: List<StripInfo>, config: StripConfig, showLabels: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // a light without desk strips still gets one bar, for the desk effect itself
        val rows = deskStrips.map { it.number }.ifEmpty { listOf(0) }
        rows.forEach { number ->
            val colors = preset.previewColors(number).map(::opaque)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showLabels && number != 0) {
                    Text(
                        config.label(number),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(52.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(if (showLabels) 14.dp else 10.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (colors.size == 1) Brush.horizontalGradient(colors + colors) else Brush.horizontalGradient(colors))
                )
            }
        }
    }
}

/**
 * Desk presets. A preset lives on the phone and holds the desk effect plus an own colour for
 * each desk strip that should not run the effect. The older one-look presets stored on the
 * light itself are listed below them.
 */
@Composable
fun PresetsTab(repo: LightingRepository) {
    val presets by AppContainer.deskPresets.collectAsState()
    val lightPresets by repo.customPresets.collectAsState()
    val config by repo.stripConfig.collectAsState()
    val info by repo.deviceInfo.collectAsState()
    val lightState by repo.lightState.collectAsState()
    val scope = rememberCoroutineScope()

    val deskStrips = config.inZone(Zone.DESK)
    val canColorStrips = info?.canEditStrips == true

    var editing by remember { mutableStateOf<DeskPreset?>(null) }
    var deleting by remember { mutableStateOf<DeskPreset?>(null) }

    /** A new preset starts as what the desk shows right now. */
    fun fromLight(): DeskPreset {
        val desk = lightState?.desk
        return DeskPreset(
            id = System.currentTimeMillis(),
            name = "Preset ${presets.size + 1}",
            effectId = desk?.effectId ?: 0,
            color = (desk?.color?.toInt()) ?: 0x0078FF,
            brightness = desk?.brightness ?: 60,
            speed = desk?.speed ?: 20,
            intensity = desk?.intensity ?: 70,
            stripColors = deskStrips.mapNotNull { s -> s.color?.let { s.number to it.toInt() } }.toMap(),
            stripEffects = deskStrips.mapNotNull { s -> s.fx?.let { s.number to StripEffect(it.effectId, it.speed, it.intensity) } }.toMap()
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Presets", style = MaterialTheme.typography.titleLarge)
            Button(onClick = { editing = fromLight() }) { Text("+ New preset") }
        }

        if (presets.isEmpty()) {
            Text(
                "No presets yet. Set the desk up the way you like it, then tap New preset: " +
                    "it starts with what the desk shows now, and each desk strip can get its own colour.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        presets.forEach { preset ->
            key(preset.id) {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(preset.name, style = MaterialTheme.typography.titleMedium)
                                val own = deskStrips.count { it.number in preset.stripColors || it.number in preset.stripEffects }
                                Text(
                                    "${effectName(preset.effectId)} · ${preset.brightness}%" +
                                        if (own > 0) " · $own strip${if (own > 1) "s" else ""} on its own" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Button(onClick = { AppContainer.applyDeskPreset(preset) }) { Text("Apply") }
                        }
                        PresetBars(preset, deskStrips, config, showLabels = true)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { editing = preset }) { Text("Edit") }
                            TextButton(onClick = { deleting = preset }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }

        if (lightPresets.isNotEmpty()) {
            Text("Saved on the light", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            lightPresets.toSortedMap().forEach { (slot, preset) ->
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(preset.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Slot $slot · ${effectName(preset.effectId)} · whole desk",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(onClick = { scope.launch { repo.send(Cmd.cpresetApply(slot)) } }) { Text("Apply") }
                        TextButton(onClick = { scope.launch { repo.send(Cmd.cpresetDelete(slot)) } }) {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    editing?.let { preset ->
        PresetEditor(
            initial = preset,
            isNew = presets.none { it.id == preset.id },
            deskStrips = deskStrips,
            config = config,
            canColorStrips = canColorStrips,
            canStripFx = info?.canStripFx == true,
            onTry = { AppContainer.applyDeskPreset(it) },
            onSave = {
                AppContainer.saveDeskPreset(it)
                editing = null
            },
            onDismiss = { editing = null }
        )
    }

    deleting?.let { preset ->
        ConfirmDialog(
            title = "Delete ${preset.name}",
            text = "The preset is removed from the phone. The light keeps showing what it shows now.",
            onConfirm = { AppContainer.deleteDeskPreset(preset.id) },
            onDismiss = { deleting = null }
        )
    }
}

@Composable
private fun ColorGrid(selected: Int?, onPick: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StripPresetColors.chunked(6).forEach { row ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                row.forEach { rgb ->
                    Swatch(color = Color(rgb.r, rgb.g, rgb.b), isActive = selected == rgb.toInt()) { onPick(rgb.toInt()) }
                }
            }
        }
    }
}

@Composable
private fun PercentSlider(label: String, value: Int, onChange: (Int) -> Unit) {
    Column {
        Text("$label · $value%", style = MaterialTheme.typography.labelLarge)
        ThinSlider(value = value.toFloat(), onValueChange = { onChange(it.toInt()) }, valueRange = 0f..100f)
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** Full-screen editor. Nothing reaches the light until "Try on the light" or the phone until "Save". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresetEditor(
    initial: DeskPreset,
    isNew: Boolean,
    deskStrips: List<StripInfo>,
    config: StripConfig,
    canColorStrips: Boolean,
    canStripFx: Boolean,
    onTry: (DeskPreset) -> Unit,
    onSave: (DeskPreset) -> Unit,
    onDismiss: () -> Unit
) {
    var preset by remember { mutableStateOf(initial) }
    val nameOk = preset.name.isNotBlank()

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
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
                        if (isNew) "New preset" else "Edit preset",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )
                    Button(onClick = { onSave(preset.copy(name = preset.name.trim())) }, enabled = nameOk) { Text("Save") }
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
                        onValueChange = { preset = preset.copy(name = it.take(DeskPreset.MAX_NAME)) },
                        label = { Text("Name") },
                        singleLine = true,
                        isError = !nameOk,
                        modifier = Modifier.fillMaxWidth()
                    )

                    PresetBars(preset, deskStrips, config, showLabels = true)

                    Section("Whole desk") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Cmd.EFFECT_NAMES.indices.forEach { id ->
                                FilterChip(
                                    selected = preset.effectId == id,
                                    onClick = { preset = preset.copy(effectId = id) },
                                    label = { Text(effectName(id)) }
                                )
                            }
                        }
                        if (preset.effectId <= 1) { // static and breathing use the desk colour
                            ColorGrid(selected = preset.color) { preset = preset.copy(color = it) }
                        }
                        PercentSlider("Brightness", preset.brightness) { preset = preset.copy(brightness = it) }
                        if (preset.effectId != 0) {
                            PercentSlider("Speed", preset.speed) { preset = preset.copy(speed = it) }
                            PercentSlider("Intensity", preset.intensity) { preset = preset.copy(intensity = it) }
                        }
                    }

                    if (!canColorStrips) {
                        Text(
                            "A colour for each desk strip needs firmware 3.1.0 or newer on the light.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Warning
                        )
                    } else {
                        deskStrips.forEach { strip ->
                            val n = strip.number
                            val own = preset.stripColors[n]
                            val fx = preset.stripEffects[n]
                            Section(config.label(n)) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = own == null && fx == null,
                                        onClick = {
                                            preset = preset.copy(stripColors = preset.stripColors - n, stripEffects = preset.stripEffects - n)
                                        },
                                        label = { Text("Same as desk") }
                                    )
                                    FilterChip(
                                        selected = own != null && fx == null,
                                        onClick = {
                                            preset = preset.copy(
                                                stripColors = preset.stripColors + (n to (own ?: preset.color)),
                                                stripEffects = preset.stripEffects - n
                                            )
                                        },
                                        label = { Text("Own colour") }
                                    )
                                    if (canStripFx) {
                                        FilterChip(
                                            selected = fx != null,
                                            onClick = {
                                                // starts as a copy of the desk effect, then the strip goes its own way
                                                if (fx == null) preset = preset.copy(
                                                    stripEffects = preset.stripEffects +
                                                        (n to StripEffect(preset.effectId, preset.speed, preset.intensity))
                                                )
                                            },
                                            label = { Text("Own effect") }
                                        )
                                    }
                                }
                                if (fx != null) {
                                    fun setFx(new: StripEffect) {
                                        preset = preset.copy(stripEffects = preset.stripEffects + (n to new))
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Cmd.EFFECT_NAMES.indices.forEach { id ->
                                            FilterChip(
                                                selected = fx.effectId == id,
                                                onClick = { setFx(fx.copy(effectId = id)) },
                                                label = { Text(effectName(id)) }
                                            )
                                        }
                                    }
                                    if (fx.effectId != 0) {
                                        PercentSlider("Speed", fx.speed) { setFx(fx.copy(speed = it)) }
                                        PercentSlider("Intensity", fx.intensity) { setFx(fx.copy(intensity = it)) }
                                    }
                                }
                                // static and breathing need a colour: the strip's own, or the desk colour
                                if ((fx == null && own != null) || (fx != null && fx.effectId <= 1)) {
                                    ColorGrid(selected = own ?: preset.color) {
                                        preset = preset.copy(stripColors = preset.stripColors + (n to it))
                                    }
                                }
                            }
                        }
                        if (!canStripFx) {
                            Text(
                                "A different effect on each strip needs firmware 3.2.0 on the light " +
                                    "(Lab → Device → Firmware update).",
                                style = MaterialTheme.typography.bodySmall,
                                color = Warning
                            )
                        }
                    }
                }

                OutlinedButton(
                    onClick = { onTry(preset) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) { Text("Try on the light") }
            }
        }
    }
}
