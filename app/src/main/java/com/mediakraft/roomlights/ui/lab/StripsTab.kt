package com.mediakraft.roomlights.ui.lab

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.protocol.StripInfo
import com.mediakraft.roomlights.protocol.Zone
import com.mediakraft.roomlights.ui.components.ConfirmDialog
import com.mediakraft.roomlights.ui.components.StripColorDialog
import com.mediakraft.roomlights.ui.components.StripColorDot
import com.mediakraft.roomlights.ui.theme.Warning
import kotlinx.coroutines.launch

private fun zoneName(zone: Zone) = if (zone == Zone.BED) "Bed" else "Desk"

/**
 * Every strip of the light: its pin, LED count, zone (Bed tab or Desk tab), direction and own colour.
 * Adding, removing, moving and colouring strips needs firmware 3.1.0 or newer, changing a pin 3.1.1.
 */
@Composable
fun StripsTab(repo: LightingRepository) {
    val config by repo.stripConfig.collectAsState()
    val info by repo.deviceInfo.collectAsState()
    val scope = rememberCoroutineScope()
    val canEdit = info?.canEditStrips == true

    var showAdd by remember { mutableStateOf(false) }
    var deleteStrip by remember { mutableStateOf<Int?>(null) }
    var colorStrip by remember { mutableStateOf<Int?>(null) }
    var pinStrip by remember { mutableStateOf<Int?>(null) }

    fun send(cmd: String) {
        scope.launch { repo.send(cmd) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Strips", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { send(Cmd.getConfig()) }) { Text("Refresh") }
                Button(onClick = { showAdd = true }, enabled = canEdit && config.hasFreeSlot) { Text("Add strip") }
            }
        }

        if (!canEdit) {
            Text(
                "This light runs firmware ${info?.fw ?: "?"} with four fixed strips. Adding strips, choosing pins, " +
                    "moving a strip between Bed and Desk and per-strip colours need firmware 3.1.0: " +
                    "install it on the Device tab (Firmware update).",
                style = MaterialTheme.typography.bodyMedium,
                color = Warning
            )
        } else if (!config.hasFreeSlot) {
            Text("All ${config.slots} strip slots are in use.", style = MaterialTheme.typography.bodyMedium)
        }

        config.strips.forEach { strip ->
            key(strip.number) {
                StripCard(
                    strip = strip,
                    label = config.label(strip.number),
                    max = config.max,
                    canEdit = canEdit,
                    onSetLength = { send(Cmd.stripLen(strip.number, it)) },
                    onReverse = { send(Cmd.stripReverse(strip.number, if (it) 1 else 0)) },
                    onZone = { send(Cmd.stripZone(strip.number, it)) },
                    onTest = { send(Cmd.testStrip(strip.number)) },
                    onPin = { pinStrip = strip.number },
                    onColor = { colorStrip = strip.number },
                    onDelete = { deleteStrip = strip.number }
                )
            }
        }
    }

    if (showAdd) {
        AddStripDialog(
            config = config,
            onAdd = { pin, leds, zone -> send(Cmd.stripAdd(pin, leds, zone)) },
            onDismiss = { showAdd = false }
        )
    }

    config.strips.firstOrNull { it.number == pinStrip }?.let { strip ->
        ChangePinDialog(
            strip = strip,
            config = config,
            supported = info?.canEditPins == true,
            onChange = { send(Cmd.stripPin(strip.number, it)) },
            onDismiss = { pinStrip = null }
        )
    }

    deleteStrip?.let { number ->
        ConfirmDialog(
            title = "Remove ${config.label(number)}",
            text = "The strip is switched off and removed from the light. The light restarts and reconnects by itself.",
            onConfirm = { send(Cmd.stripDel(number)) },
            onDismiss = { deleteStrip = null }
        )
    }

    config.strips.firstOrNull { it.number == colorStrip }?.let { strip ->
        StripColorDialog(
            label = config.label(strip.number),
            zoneName = zoneName(strip.zone).lowercase(),
            current = strip.color,
            onPick = { rgb ->
                send(if (rgb == null) Cmd.stripColorOff(strip.number) else Cmd.stripColor(strip.number, rgb.r, rgb.g, rgb.b))
            },
            onDismiss = { colorStrip = null }
        )
    }
}

@Composable
private fun StripCard(
    strip: StripInfo,
    label: String,
    max: Int,
    canEdit: Boolean,
    onSetLength: (Int) -> Unit,
    onReverse: (Boolean) -> Unit,
    onZone: (Zone) -> Unit,
    onTest: () -> Unit,
    onPin: () -> Unit,
    onColor: () -> Unit,
    onDelete: () -> Unit
) {
    var lengthText by remember(strip.leds) { mutableStateOf(strip.leds.toString()) }
    val length = lengthText.toIntOrNull()?.takeIf { it in 0..max }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Strip ${strip.number} · pin D${strip.pin}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (canEdit) OutlinedButton(onClick = onPin) { Text("Pin") }
                if (canEdit) StripColorDot(own = strip.color, onClick = onColor)
                Button(onClick = onTest) { Text("Test") }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = lengthText,
                    onValueChange = { text -> lengthText = text.filter { it.isDigit() }.take(3) },
                    label = { Text("LEDs (0-$max)") },
                    singleLine = true,
                    isError = length == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(130.dp)
                )
                Button(onClick = { length?.let(onSetLength) }, enabled = length != null && length != strip.leds) { Text("Set") }
                Spacer(modifier = Modifier.weight(1f))
                Text("Reverse")
                Checkbox(checked = strip.reversed, onCheckedChange = onReverse)
            }

            if (canEdit) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Zone.entries.forEach { zone ->
                        FilterChip(
                            selected = strip.zone == zone,
                            onClick = { if (strip.zone != zone) onZone(zone) },
                            label = { Text(zoneName(zone)) }
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    TextButton(onClick = onDelete) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

/** The strip was rewired: pick the pin it is on now. A pin of another strip is swapped with it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChangePinDialog(
    strip: StripInfo,
    config: StripConfig,
    supported: Boolean,
    onChange: (pin: Int) -> Unit,
    onDismiss: () -> Unit
) {
    var pin by remember { mutableStateOf(strip.pin) }
    val owner = config.strips.firstOrNull { it.pin == pin && it.number != strip.number }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pin of ${config.label(strip.number)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Now on D${strip.pin}. Which pin is its data wire on?", style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StripConfig.ALLOWED_PINS.forEach { p ->
                        val usedBy = config.strips.firstOrNull { it.pin == p && it.number != strip.number }
                        FilterChip(
                            selected = pin == p,
                            onClick = { pin = p },
                            label = { Text(if (usedBy == null) "D$p" else "D$p · ${config.label(usedBy.number)}") }
                        )
                    }
                }
                Text(
                    when {
                        !supported -> "Changing pins needs firmware 3.1.1. Install it on the Device tab (Firmware update)."
                        owner != null -> "${config.label(owner.number)} is on D$pin: the two strips swap pins " +
                            "(${config.label(owner.number)} moves to D${strip.pin}). The light restarts and reconnects by itself."
                        else -> "The light restarts to switch the pin and reconnects by itself after a few seconds."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (supported) MaterialTheme.colorScheme.onSurfaceVariant else Warning
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onChange(pin)
                    onDismiss()
                },
                enabled = supported && pin != strip.pin
            ) { Text(if (owner != null) "Swap" else "Change") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun AddStripDialog(
    config: StripConfig,
    onAdd: (pin: Int, leds: Int, zone: Zone) -> Unit,
    onDismiss: () -> Unit
) {
    val freePins = config.freePins
    var pin by remember { mutableStateOf(freePins.firstOrNull()) }
    var ledsText by remember { mutableStateOf("30") }
    var zone by remember { mutableStateOf(Zone.DESK) }
    val leds = ledsText.toIntOrNull()?.takeIf { it in 1..config.max }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add strip") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Data pin on the ESP32", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    freePins.forEach { p ->
                        FilterChip(selected = pin == p, onClick = { pin = p }, label = { Text("D$p") })
                    }
                }
                OutlinedTextField(
                    value = ledsText,
                    onValueChange = { text -> ledsText = text.filter { it.isDigit() }.take(3) },
                    label = { Text("Number of LEDs (1-${config.max})") },
                    singleLine = true,
                    isError = leds == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                Text("Where is it?", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Zone.entries.forEach { z ->
                        FilterChip(selected = zone == z, onClick = { zone = z }, label = { Text("${zoneName(z)} tab") })
                    }
                }
                Text(
                    "The light restarts to switch the new pin on and reconnects by itself after a few seconds.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val p = pin
                    if (p != null && leds != null) {
                        onAdd(p, leds, zone)
                        onDismiss()
                    }
                },
                enabled = pin != null && leds != null
            ) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
