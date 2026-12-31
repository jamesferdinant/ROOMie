package com.mediakraft.roomlights.ui.bed

import com.mediakraft.roomlights.ui.components.AppSwitch

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import com.mediakraft.roomlights.data.toInt
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.LedFrame
import com.mediakraft.roomlights.protocol.Rgb
import com.mediakraft.roomlights.protocol.Zone
import com.mediakraft.roomlights.ui.components.ColorMixer
import com.mediakraft.roomlights.ui.components.GlassCard
import com.mediakraft.roomlights.ui.components.GlowSlider
import com.mediakraft.roomlights.ui.components.LedRow
import com.mediakraft.roomlights.ui.components.PowerRing
import com.mediakraft.roomlights.ui.components.SectionLabel
import com.mediakraft.roomlights.ui.components.StripColorDialog
import com.mediakraft.roomlights.ui.components.StripColorDot
import com.mediakraft.roomlights.ui.components.Swatch
import com.mediakraft.roomlights.ui.components.rememberSmoothedFrame
import kotlinx.coroutines.launch

/** Average colour of the bed strips (FRAME indices [bedIndices]), or null when there is nothing to average. */
private fun averageBedColor(frame: LedFrame?, bedIndices: List<Int>): Color? {
    val leds: List<Int> = bedIndices.flatMap { frame?.strips?.getOrNull(it)?.toList() ?: emptyList() }
    if (leds.isEmpty()) return null
    var r = 0L
    var g = 0L
    var b = 0L
    for (c in leds) {
        r += (c shr 16) and 0xFF
        g += (c shr 8) and 0xFF
        b += c and 0xFF
    }
    // the frame is already dimmed by the level; the glow strength adds that back, so normalise the hue
    val peak = maxOf(r, g, b)
    if (peak == 0L) return null
    return Color((r * 255 / peak).toInt(), (g * 255 / peak).toInt(), (b * 255 / peak).toInt())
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

@Composable
fun BedScreen() {
    val repo = AppContainer.lightingRepository
    val lightState by repo.lightState.collectAsState()
    val frame by repo.currentFrame.collectAsState()
    val config by repo.stripConfig.collectAsState()
    val deviceInfo by repo.deviceInfo.collectAsState()
    val scope = rememberCoroutineScope()

    val bedState = lightState?.bed
    val isOn = bedState?.on == true
    val brightness = bedState?.brightness ?: 40
    val level = bedState?.level ?: 0
    val fadeMs = bedState?.fadeMs ?: 3000
    val rgb = bedState?.color ?: Rgb(255, 120, 50)
    val color = Color(rgb.r, rgb.g, rgb.b)

    val bedStrips = config.inZone(Zone.BED)
    val canColorStrips = deviceInfo?.canEditStrips == true
    val canDimStrips = deviceInfo?.canStripBright == true
    val followsMood = lightState?.moodBed == true
    val moodPlaying = (lightState?.moodId ?: 0) != 0
    var colorStrip by remember { mutableStateOf<Int?>(null) }
    bedStrips.firstOrNull { it.number == colorStrip }?.let { strip ->
        StripColorDialog(
            label = config.label(strip.number),
            zoneName = "bed",
            current = strip.color,
            onPick = { picked ->
                scope.launch {
                    repo.send(if (picked == null) Cmd.stripColorOff(strip.number) else Cmd.stripColor(strip.number, picked.r, picked.g, picked.b))
                }
            },
            onDismiss = { colorStrip = null }
        )
    }

    val smoothed = rememberSmoothedFrame(frame)
    // glow colour = average of the bed LEDs, glow strength = how far the fade has got
    val glowColor = averageBedColor(frame, bedStrips.map { it.number - 1 }) ?: color
    val flatColor = Color(rgb.r * level / 100, rgb.g * level / 100, rgb.b * level / 100)

    // the bed light washes over the top of the tab: its colour, as strong as the fade has got
    val strength = level / 100f
    Column(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(
                    Brush.verticalGradient(
                        listOf(glowColor.copy(alpha = strength * 0.38f), glowColor.copy(alpha = strength * 0.06f), Color.Transparent)
                    )
                )
            }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ---- the bed light at a glance: how bright, what it is doing, and its power button ----
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = "$brightness",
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
            val statusText = when {
                bedState == null -> "Waiting for the light…"
                followsMood && moodPlaying -> "Playing the mood light"
                !isOn && level == 0 -> "Off"
                isOn && level < brightness -> "Fading in… $level%"
                level > (if (isOn) brightness else 0) -> "Fading out… $level%"
                else -> "On"
            }
            SectionLabel(statusText)
            Spacer(modifier = Modifier.height(4.dp))
            PowerRing(
                isOn = isOn,
                accentColor = color,
                onClick = {
                    scope.launch {
                        repo.send(if (isOn) Cmd.bedOff() else Cmd.bedOn())
                    }
                }
            )
        }

        Panel(if (canDimStrips && bedStrips.size > 1) "Brightness · both lamps" else "Brightness") {
            GlowSlider(
                value = brightness.toFloat(),
                onValueChange = { scope.launch { repo.send(Cmd.bedBrightness(it.toInt())) } }
            )
        }

        // one dot per LED, live from the FRAME, for every strip that belongs to the bed
        Panel("Lamps") {
            if (bedStrips.isEmpty()) {
                Text(
                    text = "No bed strips. Add one in Lab → Strips.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            bedStrips.forEach { strip ->
                LedRow(
                    label = config.label(strip.number),
                    ledCount = strip.leds,
                    onToggle = { AppContainer.setStripEnabled(strip.number, it) },
                    trailing = if (canColorStrips) {
                        { StripColorDot(own = strip.color, onClick = { colorStrip = strip.number }) }
                    } else null
                ) { i ->
                    smoothed.color(strip.number - 1, i)
                        ?: strip.color?.let { Color(it.r * level / 100, it.g * level / 100, it.b * level / 100) }
                        ?: flatColor
                }
                // each bed lamp has its own brightness, a share of the bed brightness above
                if (canDimStrips) key(strip.number) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "${strip.brightness}%",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(44.dp)
                        )
                        Box(modifier = Modifier.weight(1f)) {
                            GlowSlider(
                                value = strip.brightness.toFloat(),
                                onValueChange = { scope.launch { repo.send(Cmd.stripBright(strip.number, it.toInt())) } }
                            )
                        }
                    }
                }
            }
            if (frame == null) {
                Text(
                    text = "approximate preview",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // swatches for one tap, the mixer for anything else: the bed follows while a bar is
        // dragged, so the colour can be judged on the lamp itself
        Panel("Colour") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val swatches = listOf(
                    "Warm white" to Rgb(255, 170, 90),
                    "Amber" to Rgb(255, 120, 30),
                    "Night red" to Rgb(255, 20, 0),
                    "Moon blue" to Rgb(60, 90, 255),
                    "Soft pink" to Rgb(255, 80, 140)
                )
                swatches.forEach { (_, swRgb) ->
                    Swatch(
                        color = Color(swRgb.r, swRgb.g, swRgb.b),
                        isActive = rgb == swRgb,
                        onClick = {
                            scope.launch {
                                repo.send(Cmd.bedColor(swRgb.r, swRgb.g, swRgb.b))
                            }
                        }
                    )
                }
            }
            ColorMixer(
                color = rgb.toInt(),
                onChange = { c -> scope.launch { repo.send(Cmd.bedColor((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) } }
            )
        }

        Panel("Fade time") {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val fades = listOf(1000 to "1s", 2000 to "2s", 3000 to "3s", 5000 to "5s", 10000 to "10s")
                fades.forEach { (ms, label) ->
                    FilterChip(
                        selected = fadeMs == ms,
                        onClick = {
                            scope.launch { repo.send(Cmd.bedFade(ms)) }
                        },
                        label = { Text(label) }
                    )
                }
            }
        }

        // the mood light is for the desk; with this on, the bed lamps play it too
        if (deviceInfo?.canMoodBed == true) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Follow the mood light", style = MaterialTheme.typography.titleMedium)
                        Text(
                            when {
                                !followsMood -> "Off: the bed is its own light."
                                moodPlaying -> "On: the bed is playing the mood. Its own colour comes back when the mood stops."
                                else -> "On: the bed joins in when a mood plays on the desk."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    AppSwitch(
                        checked = followsMood,
                        onCheckedChange = { on -> scope.launch { repo.send(Cmd.moodBed(on)) } }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
    }
}
