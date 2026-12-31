package com.mediakraft.roomlights.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.protocol.LedFrame
import kotlin.math.ceil
import kotlin.math.pow

val LedOffColor = Color(0xFF262B36)

/** One LED: a dark socket that is always visible, the lit colour on top and a soft halo when bright. */
fun DrawScope.drawLedDot(center: Offset, radius: Float, color: Color) {
    drawCircle(LedOffColor, radius, center)
    val brightness = maxOf(color.red, color.green, color.blue)
    if (brightness > 0.02f) {
        drawCircle(color.copy(alpha = 0.25f * brightness), radius * 2.2f, center)
        drawCircle(color, radius, center)
    }
}

/**
 * A FRAME holds what each LED is driven with, and a real LED at a tenth of its power still
 * looks clearly lit while a screen pixel at a tenth is nearly black. This lifts dim colours
 * so the preview looks as bright as the strip does; the hue stays the same.
 */
fun displayColor(argb: Int): Color {
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    val peak = maxOf(r, g, b)
    if (peak == 0) return Color.Black
    val k = 255.0 * (peak / 255.0).pow(0.4) / peak
    return Color((r * k).toInt().coerceAtMost(255), (g * k).toInt().coerceAtMost(255), (b * k).toInt().coerceAtMost(255))
}

/**
 * Blends from the previous FRAME to the newest one over 80 ms, so 12 fps looks continuous.
 * Read [color] inside a draw block: only the drawing is redone while the blend runs.
 */
class SmoothedFrame {
    private var from: List<IntArray>? = null
    private var to: List<IntArray>? = null
    val progress = Animatable(1f)

    // Counts the frames. [color] reads it first, so a preview that was drawn before the first
    // frame arrived (and so got no colours) is still drawn again once frames come in.
    private var frames by mutableIntStateOf(0)

    fun retarget(strips: List<IntArray>?) {
        frames++
        val previous = to
        from = if (previous != null && strips != null && previous.map { it.size } == strips.map { it.size }) {
            val t = progress.value
            previous.mapIndexed { s, target -> IntArray(target.size) { i -> blend(from?.get(s)?.getOrNull(i) ?: target[i], target[i], t) } }
        } else {
            strips
        }
        to = strips
    }

    /** Colour of LED [index] of strip [strip] (0-based), or null when there is no frame. */
    fun color(strip: Int, index: Int): Color? {
        frames
        val target = to?.getOrNull(strip)?.getOrNull(index) ?: return null
        val start = from?.getOrNull(strip)?.getOrNull(index) ?: target
        return displayColor(blend(start, target, progress.value))
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun channel(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * t).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}

@Composable
fun rememberSmoothedFrame(frame: LedFrame?): SmoothedFrame {
    val smoothed = remember { SmoothedFrame() }
    LaunchedEffect(frame) {
        smoothed.retarget(frame?.strips)
        smoothed.progress.snapTo(0f)
        smoothed.progress.animateTo(1f, tween(durationMillis = 80, easing = LinearEasing))
    }
    return smoothed
}

/** The TEST_STRIP chase the light plays for 3 s: LED 0 red, a white runner from LED 0 to the end. */
const val IDENTIFY_DURATION_MS = 3000L

fun identifyColor(index: Int, ledCount: Int, progress: Float): Color {
    val runner = (progress * ledCount).toInt().coerceAtMost(ledCount - 1)
    return when (index) {
        runner -> Color.White
        0 -> Color.Red
        else -> Color.Black
    }
}

/** Identify animation state: which strip (protocol number, 1-based) is chasing and how far it is (0..1). */
class IdentifyState {
    var strip by mutableStateOf<Int?>(null)
        private set
    var progress by mutableStateOf(0f)
        private set
    private var run by mutableStateOf(0)

    fun start(stripNumber: Int) {
        strip = stripNumber
        progress = 0f
        run++
    }

    @Composable
    fun Animate() {
        val current = strip
        LaunchedEffect(current, run) {
            if (current == null) return@LaunchedEffect
            val startedAt = withFrameMillis { it }
            while (true) {
                val elapsed = withFrameMillis { it } - startedAt
                if (elapsed >= IDENTIFY_DURATION_MS) break
                progress = elapsed.toFloat() / IDENTIFY_DURATION_MS
            }
            strip = null
        }
    }
}

/**
 * A labelled row of LEDs, one dot per LED. Dots shrink from 8 dp to 4 dp to fit the width
 * and wrap onto more lines when even 4 dp is too wide.
 */
@Composable
fun LedRow(
    label: String,
    ledCount: Int,
    modifier: Modifier = Modifier,
    onToggle: ((Boolean) -> Unit)? = null,
    /** Extra controls between the label and the switch (the strip's colour dot). */
    trailing: (@Composable () -> Unit)? = null,
    colorOf: (Int) -> Color
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = if (ledCount > 0) "$label · $ledCount LEDs" else "$label · Off (0 LEDs)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            trailing?.invoke()
            if (onToggle != null) {
                AppSwitch(checked = ledCount > 0, onCheckedChange = onToggle)
            }
        }
        if (ledCount > 0) BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val gap = 0.35f // space between dots, as a fraction of the dot size
            val fitted = maxWidth.value / (ledCount * (1f + gap))
            val dot = fitted.coerceIn(4f, 8f)
            val perLine = (maxWidth.value / (dot * (1f + gap))).toInt().coerceAtLeast(1)
            val lines = ceil(ledCount / perLine.toFloat()).toInt()
            val pitch = dot * (1f + gap)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height((lines * pitch * 1.6f + 6f).dp)
            ) {
                val pitchPx = pitch.dp.toPx()
                val radius = dot.dp.toPx() / 2f
                val lineHeight = pitchPx * 1.6f
                for (i in 0 until ledCount) {
                    val line = i / perLine
                    val column = i % perLine
                    val inLine = if (line == lines - 1) ledCount - line * perLine else perLine
                    val startX = (size.width - inLine * pitchPx) / 2f + pitchPx / 2f
                    val center = Offset(startX + column * pitchPx, 3.dp.toPx() + lineHeight / 2f + line * lineHeight)
                    drawLedDot(center, radius, colorOf(i))
                }
            }
        }
    }
}

/** Thin ring used to mark LED 0 (the data input end). */
fun DrawScope.drawLedZeroRing(center: Offset, radius: Float) {
    drawCircle(Color.White, radius, center, style = Stroke(width = radius * 0.28f))
}
