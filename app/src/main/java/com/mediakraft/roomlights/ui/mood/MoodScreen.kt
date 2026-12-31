package com.mediakraft.roomlights.ui.mood

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import com.mediakraft.roomlights.ui.components.SectionLabel
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.Zone
import com.mediakraft.roomlights.ui.components.ConfirmDialog
import com.mediakraft.roomlights.ui.theme.Success
import com.mediakraft.roomlights.ui.theme.Warning
import kotlinx.coroutines.launch

/** "Instant", "0.5 sec", "4 sec" */
fun transitionLabel(ms: Int): String = when {
    ms <= 0 -> "Instant"
    ms % 1000 == 0 -> "${ms / 1000} sec"
    else -> "${ms / 100 / 10.0} sec"
}

/**
 * Mood Light: looks for the desk, saved on the phone. Activating one sends it to the light,
 * which then animates it by itself on the desk strips (and on the bed, when the bed is set to
 * follow in the Bed tab). The preview is drawn by the phone.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MoodScreen() {
    val repo = AppContainer.lightingRepository
    val presets by AppContainer.moodPresets.collectAsState()
    val lightState by repo.lightState.collectAsState()
    val connState by repo.connState.collectAsState()
    val config by repo.stripConfig.collectAsState()
    val info by repo.deviceInfo.collectAsState()
    val scope = rememberCoroutineScope()

    // only what the light itself reports counts as playing, and only while it is connected
    val playingId = if (connState.canSend) lightState?.moodId ?: 0 else 0
    val active = presets.firstOrNull { playingId != 0 && it.wireId == playingId }

    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editing by remember { mutableStateOf<MoodPreset?>(null) }
    var deleting by remember { mutableStateOf<MoodPreset?>(null) }
    var sendingId by remember { mutableStateOf<Long?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val previewed = presets.firstOrNull { it.id == selectedId } ?: active ?: presets.firstOrNull()
    val leds = config.inZone(Zone.DESK).maxOfOrNull { it.leds }?.coerceIn(12, 150) ?: 40
    val preview = rememberMoodPreview(previewed, leds, blendMs = (previewed?.transitionMs ?: 0).coerceIn(250, 3000).toLong())

    fun activate(preset: MoodPreset) {
        selectedId = preset.id
        sendingId = preset.id
        notice = null
        scope.launch {
            val result = AppContainer.playMood(preset)
            sendingId = null
            notice = result.message
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .moodAmbient(preview)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // live preview of the selected mood: the strip itself, floating over the page
        Column(modifier = Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionLabel(if (previewed == null) "Live preview" else "Live preview · ${previewed.name}")
            MoodStrip(preview)
        }

        if (info?.isFinal == false) {
            Text(
                "This app is made for the final firmware 4.0.0; the light has ${info?.fw}, so some moods will not play. " +
                    "Upload firmware_final from the Arduino IDE.",
                style = MaterialTheme.typography.bodyMedium,
                color = Warning
            )
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Warning) }

        // what the light is playing right now
        if (playingId != 0) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(Success))
                            Text("ACTIVE", style = MaterialTheme.typography.labelSmall, color = Success)
                        }
                        if (active == null) {
                            Text("A mood that is not saved on this phone", style = MaterialTheme.typography.titleMedium)
                        } else {
                            Text(active.name, style = MaterialTheme.typography.headlineMedium)
                            Text(MoodPreset.colorNames(active.colors), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "${active.moodEffect.label} · ${active.brightness}% · ${transitionLabel(active.transitionMs)} transition",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(onClick = { scope.launch { repo.send(Cmd.moodOff()) } }) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Stop", modifier = Modifier.padding(start = 4.dp))
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionLabel("Presets")
            FilledTonalButton(onClick = {
                editing = MoodPreset(id = System.currentTimeMillis(), name = "Mood ${presets.size + 1}")
            }) { Text("+ Create preset") }
        }

        if (presets.isEmpty()) {
            Text(
                "No mood presets yet. Tap Create preset to make one.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        presets.forEach { preset ->
            key(preset.id) {
                val isActive = active?.id == preset.id
                val isPreviewed = previewed?.id == preset.id
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (isPreviewed) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, CardDefaults.shape) else Modifier
                        )
                        .clickable { selectedId = preset.id }
                ) {
                    Column(
                        modifier = Modifier.padding(start = 18.dp, end = 14.dp, top = 14.dp, bottom = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(preset.name, style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "${preset.moodEffect.label} · ${preset.brightness}% · ${transitionLabel(preset.transitionMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            when {
                                sendingId == preset.id -> CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                                isActive -> Text("● ACTIVE", style = MaterialTheme.typography.labelSmall, color = Success)
                                else -> FilledIconButton(onClick = { activate(preset) }, modifier = Modifier.size(46.dp)) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = "Activate ${preset.name}")
                                }
                            }
                        }
                        MoodBar(preset.colors, modifier = Modifier.padding(end = 4.dp))
                        // the quiet actions: there when wanted, out of the way otherwise
                        val quiet = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { editing = preset }, colors = quiet) { Text("Edit") }
                            TextButton(onClick = {
                                val copy = preset.copy(
                                    id = System.currentTimeMillis(),
                                    name = "${preset.name} copy".take(MoodPreset.MAX_NAME)
                                )
                                AppContainer.saveMoodPreset(copy)
                                selectedId = copy.id
                            }, colors = quiet) { Text("Duplicate") }
                            TextButton(onClick = { deleting = preset }, colors = quiet) {
                                Text("Delete", color = MaterialTheme.colorScheme.error.copy(alpha = 0.8f))
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { preset ->
        MoodEditor(
            initial = preset,
            isNew = presets.none { it.id == preset.id },
            leds = leds,
            onTry = { activate(it) },
            onSave = {
                AppContainer.saveMoodPreset(it)
                selectedId = it.id
                editing = null
                if (active?.id == it.id) activate(it) // the light keeps playing what was saved
            },
            onDismiss = { editing = null }
        )
    }

    deleting?.let { preset ->
        ConfirmDialog(
            title = "Delete ${preset.name}",
            text = "The preset is removed from the phone. The light keeps showing what it shows now.",
            onConfirm = { AppContainer.deleteMoodPreset(preset.id) },
            onDismiss = { deleting = null }
        )
    }
}
