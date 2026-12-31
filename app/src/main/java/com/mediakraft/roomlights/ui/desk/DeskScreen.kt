package com.mediakraft.roomlights.ui.desk

import com.mediakraft.roomlights.ui.components.AppSwitch

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.data.toRgb
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.Zone
import com.mediakraft.roomlights.ui.components.StripColorDialog
import com.mediakraft.roomlights.ui.components.StripColorDot
import com.mediakraft.roomlights.ui.components.GlowSlider
import com.mediakraft.roomlights.ui.components.PowerRing
import androidx.compose.runtime.saveable.rememberSaveable
import com.mediakraft.roomlights.ui.components.IdentifyState
import com.mediakraft.roomlights.ui.components.rememberSmoothedFrame
import com.mediakraft.roomlights.ui.components.SectionLabel
import com.mediakraft.roomlights.ui.mood.MoodBar
import com.mediakraft.roomlights.ui.mood.MoodEditor
import com.mediakraft.roomlights.ui.theme.Success
import kotlinx.coroutines.launch

/** [onEditingLayout] says when the desk builder is open: it needs sideways drags, so tab swiping must wait. */
@Composable
fun DeskScreen(onEditingLayout: (Boolean) -> Unit = {}) {
    val repo = AppContainer.lightingRepository
    val lightState by repo.lightState.collectAsState()
    val frame by repo.currentFrame.collectAsState()
    val scope = rememberCoroutineScope()

    val deskState = lightState?.desk
    val isOn = deskState?.on == true
    val brightness = deskState?.brightness ?: 60
    val rgb = deskState?.color ?: com.mediakraft.roomlights.protocol.Rgb(0, 120, 255)

    var viewTop by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(editing) { onEditingLayout(editing) }
    var editingMood by remember { mutableStateOf<MoodPreset?>(null) }

    val savedLayout by AppContainer.deskLayout.collectAsState()
    val moods by AppContainer.moodPresets.collectAsState()
    val connState by repo.connState.collectAsState()
    // the mood light plays on the desk; only what the light itself reports counts, so after a
    // reconnect this is filled in again from the first STATE the light sends
    val playingId = if (connState.canSend) lightState?.moodId ?: 0 else 0
    val mood = moods.firstOrNull { playingId != 0 && it.wireId == playingId }
    val config by repo.stripConfig.collectAsState()
    val deviceInfo by repo.deviceInfo.collectAsState()
    // the desk tab shows exactly the strips the light has in the DESK zone
    val deskStrips = config.inZone(Zone.DESK)
    val layout = remember(savedLayout, deskStrips.map { it.number }) { savedLayout.withStrips(deskStrips.map { it.number }) }
    val canColorStrips = deviceInfo?.canEditStrips == true
    var colorStrip by remember { mutableStateOf<Int?>(null) }
    deskStrips.firstOrNull { it.number == colorStrip }?.let { strip ->
        StripColorDialog(
            label = config.label(strip.number),
            zoneName = "desk",
            current = strip.color,
            onPick = { picked ->
                scope.launch {
                    repo.send(
                        if (picked == null) Cmd.stripColorOff(strip.number)
                        else Cmd.stripColor(strip.number, picked.r, picked.g, picked.b)
                    )
                }
            },
            onDismiss = { colorStrip = null }
        )
    }
    val smoothed = rememberSmoothedFrame(frame)
    val identify = remember { IdentifyState() }
    identify.Animate()
    // without live FRAMEs the preview can only show one flat colour: the playing mood's, or the desk's
    val flatColor = when {
        mood != null -> (mood.colors.firstOrNull() ?: 0xFFFFFF).toRgb().let {
            Color(it.r * mood.brightness / 100, it.g * mood.brightness / 100, it.b * mood.brightness / 100)
        }
        isOn -> Color(rgb.r * brightness / 100, rgb.g * brightness / 100, rgb.b * brightness / 100)
        else -> Color.Black
    }

    if (editing) {
        DeskBuilderScreen(
            initial = layout,
            config = config,
            onSave = { AppContainer.saveDeskLayout(it) },
            onIdentify = { strip -> scope.launch { repo.send(Cmd.testStrip(strip)) } },
            onClose = { editing = false }
        )
        return
    }

    editingMood?.let { preset ->
        MoodEditor(
            initial = preset,
            isNew = false,
            leds = deskStrips.maxOfOrNull { it.leds }?.coerceIn(12, 150) ?: 40,
            onTry = { scope.launch { AppContainer.playMood(it) } },
            onSave = {
                AppContainer.saveMoodPreset(it)
                editingMood = null
                scope.launch { AppContainer.playMood(it) } // the light keeps playing what was saved
            },
            onDismiss = { editingMood = null }
        )
    }

    // ---- the big power button: the whole desk, whatever it is showing ----
    val deskLit = playingId != 0 || isOn
    // a mood that the button switched off comes back with the next press
    var resumeMoodId by rememberSaveable { mutableStateOf<Long?>(null) }
    val powerColor = (mood?.colors?.firstOrNull()?.let { Color(0xFF000000.toInt() or it) }) ?: Color(rgb.r, rgb.g, rgb.b)
    fun togglePower() {
        scope.launch {
            if (deskLit) {
                resumeMoodId = mood?.id
                repo.send(Cmd.deskOff()) // also ends a playing mood: the desk goes dark
            } else {
                val again = moods.firstOrNull { it.id == resumeMoodId }
                resumeMoodId = null
                if (again != null) AppContainer.playMood(again) else repo.send(Cmd.deskOn())
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // the desk light fills the whole tab: the average colour of its LEDs, as strong as they are lit
            .drawBehind {
                var r = 0f
                var g = 0f
                var b = 0f
                var n = 0
                for (strip in deskStrips) {
                    for (i in 0 until strip.leds step 3) {
                        val c = if (identify.strip == strip.number) Color.Black else smoothed.color(strip.number - 1, i) ?: flatColor
                        r += c.red; g += c.green; b += c.blue
                        n++
                    }
                }
                if (n > 0) {
                    val peak = maxOf(r, g, b) / n
                    if (peak > 0.02f) {
                        val hue = Color(r / n / peak, g / n / peak, b / n / peak)
                        drawRect(
                            Brush.verticalGradient(
                                listOf(hue.copy(alpha = peak * 0.45f), hue.copy(alpha = peak * 0.10f), Color.Transparent)
                            )
                        )
                    }
                }
            }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = viewTop, onClick = { viewTop = true }, label = { Text("TOP") })
                FilterChip(selected = !viewTop, onClick = { viewTop = false }, label = { Text("ROOM") })
            }
            TextButton(onClick = { editing = true }) {
                Text("✎ Edit")
            }
        }

        // the desk itself, with the light its strips throw
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(230.dp),
            contentAlignment = Alignment.Center
        ) {
            if (viewTop) {
                DeskPreview2D(layout, config, smoothed, flatColor, identify)
            } else {
                RoomView3D(layout, config, smoothed, flatColor, identify)
            }
            if (frame == null) {
                Text(
                    text = "approximate preview",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }

        // ---- the desk at a glance: how bright, what it is showing, and its power button ----
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = "${mood?.brightness ?: brightness}",
                    style = MaterialTheme.typography.displayLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "%",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 2.dp, bottom = 14.dp)
                )
            }
            SectionLabel(
                when {
                    lightState == null -> "Waiting for the light…"
                    playingId != 0 -> "Playing · ${mood?.name ?: "a mood"}"
                    isOn -> "On"
                    else -> "Off"
                }
            )
            Spacer(modifier = Modifier.height(4.dp))
            PowerRing(isOn = deskLit, accentColor = powerColor, onClick = { togglePower() })
        }

        // while a mood plays this is the mood's brightness (the desk's own would end the mood)
        Panel("Brightness") {
            GlowSlider(
                value = (mood?.brightness ?: brightness).toFloat(),
                onValueChange = { newVal ->
                    if (mood != null) AppContainer.adjustMood(mood.copy(brightness = newVal.toInt()))
                    else scope.launch { repo.send(Cmd.deskBrightness(newVal.toInt())) }
                },
                onValueChangeFinished = {}
            )
        }

        // the mood that is playing, and its controls
        Panel(if (playingId != 0) "Now playing" else "Mood light") {
            if (playingId == 0) {
                Text(
                    "No mood is playing. Start one in the Mood Light tab; it shows up here with its controls.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        mood?.name ?: "A mood that is not saved on this phone",
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.weight(1f)
                    )
                    if (mood != null) TextButton(onClick = { editingMood = mood }) { Text("Edit") }
                    OutlinedButton(onClick = { scope.launch { repo.send(Cmd.moodOff()) } }) { Text("Stop") }
                }
            }
            if (mood != null) {
                MoodBar(mood.colors)
                Text(
                    "${MoodPreset.colorNames(mood.colors)} · ${mood.moodEffect.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (mood.moodEffect.usesSpeed) {
                    Text("Speed · ${mood.speed}%", style = MaterialTheme.typography.labelLarge)
                    GlowSlider(
                        value = mood.speed.toFloat(),
                        onValueChange = { AppContainer.adjustMood(mood.copy(speed = it.toInt())) }
                    )
                }
                Text("Saturation · ${mood.saturation}%", style = MaterialTheme.typography.labelLarge)
                GlowSlider(
                    value = mood.saturation.toFloat(),
                    onValueChange = { AppContainer.adjustMood(mood.copy(saturation = it.toInt())) }
                )
            }
        }

        // each desk strip can be switched on its own and given its own colour
        Panel("Strips") {
            if (deskStrips.isEmpty()) {
                Text(
                    "No desk strips. Add one in Lab → Strips.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            deskStrips.forEach { strip ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${config.label(strip.number)} · ${strip.leds} LEDs",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f)
                    )
                    if (canColorStrips) StripColorDot(own = strip.color, onClick = { colorStrip = strip.number })
                    AppSwitch(
                        checked = strip.leds > 0,
                        onCheckedChange = { AppContainer.setStripEnabled(strip.number, it) }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
    }
}

/** One group of controls: a caption and what belongs to it, on a glass panel. */
@Composable
private fun Panel(label: String, content: @Composable ColumnScope.() -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel(label)
            content()
        }
    }
}
