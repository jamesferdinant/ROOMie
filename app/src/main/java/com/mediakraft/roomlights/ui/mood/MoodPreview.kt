package com.mediakraft.roomlights.ui.mood

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.data.MoodRender

private fun opaque(rgb: Int) = Color(0xFF000000.toInt() or rgb)

/** How bright a mood is drawn on the screen: a dim mood still shows its colours. */
private fun displayLevel(brightness: Int): Double = if (brightness <= 0) 0.0 else 0.45 + 0.55 * brightness / 100.0

/**
 * The preview of one mood, redrawn every frame. When the mood (or one of its settings) changes,
 * the preview blends from what it shows at that moment to the new look, like the light does.
 * Read [colors] inside a draw block after reading [frameMs]: only the drawing is redone.
 */
class MoodPreviewState {
    var frameMs by mutableLongStateOf(0L)
        private set

    /** One 0xRRGGBB per LED. */
    var colors: IntArray = IntArray(0)
        private set

    private var look: MoodPreset? = null
    private var started = false
    private var from: IntArray? = null
    private var blendStart = 0L
    private var blendMs = 0L

    fun update(preset: MoodPreset?, leds: Int, nowMs: Long, blend: Long) {
        val wanted = preset?.copy(id = 0, name = "") // the name does not change the light
        if (!started || wanted != look) {
            if (started && colors.size == leds) {
                from = colors.copyOf()
                blendStart = nowMs
                blendMs = blend
            }
            look = wanted
            started = true
        }

        val target = if (preset == null) IntArray(leds) else
            MoodRender.frame(preset, leds, nowMs / 1000.0, displayLevel(preset.brightness))
        val old = from
        val elapsed = nowMs - blendStart
        colors = if (old != null && old.size == leds && elapsed < blendMs) {
            val p = elapsed.toFloat() / blendMs
            val eased = p * p * (3f - 2f * p)
            IntArray(leds) { mix(old[it], target[it], eased) }
        } else {
            from = null
            target
        }
        frameMs = nowMs
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun channel(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * t).toInt().coerceIn(0, 255)
        }
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}

@Composable
fun rememberMoodPreview(preset: MoodPreset?, leds: Int, blendMs: Long): MoodPreviewState {
    val state = remember { MoodPreviewState() }
    val current by rememberUpdatedState(preset)
    val count by rememberUpdatedState(leds.coerceAtLeast(2))
    val blend by rememberUpdatedState(blendMs)
    LaunchedEffect(state) {
        while (true) withFrameMillis { state.update(current, count, it, blend) }
    }
    return state
}

/** The strip as a band of light: a soft glow, the lit core, and a faint dot per LED. */
@Composable
fun MoodStrip(state: MoodPreviewState, modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
    ) {
        state.frameMs // redraw every frame
        val leds = state.colors
        if (leds.size < 2) return@Canvas
        val colors = leds.map(::opaque)

        val h = size.height
        val core = h * 0.30f
        val pad = h * 0.25f
        // glow: the same colours, wider and fainter, twice
        drawRoundRect(
            brush = Brush.horizontalGradient(colors.map { it.copy(alpha = 0.16f) }),
            cornerRadius = CornerRadius(h / 2f)
        )
        drawRoundRect(
            brush = Brush.horizontalGradient(colors.map { it.copy(alpha = 0.30f) }, startX = pad * 0.5f, endX = size.width - pad * 0.5f),
            topLeft = Offset(pad * 0.5f, h * 0.20f),
            size = Size(size.width - pad, h * 0.60f),
            cornerRadius = CornerRadius(h * 0.30f)
        )
        drawRoundRect(
            brush = Brush.horizontalGradient(colors, startX = pad, endX = size.width - pad),
            topLeft = Offset(pad, (h - core) / 2f),
            size = Size(size.width - pad * 2f, core),
            cornerRadius = CornerRadius(core / 2f)
        )
        // the LEDs themselves, only just visible
        val step = (size.width - pad * 2f - core) / (leds.size - 1)
        val radius = minOf(core * 0.22f, step * 0.35f)
        for (i in leds.indices) {
            drawCircle(Color.White.copy(alpha = 0.22f), radius, Offset(pad + core / 2f + i * step, h / 2f))
        }
    }
}

/** A soft wash of the mood's colours behind the tab. Kept faint, and it only moves as slowly as the light. */
fun Modifier.moodAmbient(state: MoodPreviewState): Modifier = drawBehind {
    state.frameMs
    val leds = state.colors
    if (leds.size < 2) return@drawBehind
    val spots = listOf(
        leds.first() to Offset(size.width * 0.15f, size.height * 0.12f),
        leds[leds.size / 2] to Offset(size.width * 0.85f, size.height * 0.45f),
        leds.last() to Offset(size.width * 0.25f, size.height * 0.90f)
    )
    for ((rgb, center) in spots) {
        val radius = size.width * 0.85f
        drawCircle(
            brush = Brush.radialGradient(listOf(opaque(rgb).copy(alpha = 0.20f), Color.Transparent), center = center, radius = radius),
            radius = radius,
            center = center
        )
    }
}

/** The colours of a preset as a still bar, for its card. */
@Composable
fun MoodBar(colors: List<Int>, modifier: Modifier = Modifier) {
    val shown = colors.ifEmpty { listOf(0xFFFFFF) }.map(::opaque)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(14.dp)
            .clip(RoundedCornerShape(50))
            .background(Brush.horizontalGradient(if (shown.size == 1) shown + shown else shown))
    )
}
