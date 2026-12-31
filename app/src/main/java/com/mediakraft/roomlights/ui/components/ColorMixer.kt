package com.mediakraft.roomlights.ui.components

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

private fun hsvToRgb(h: Float, s: Float, v: Float): Int =
    android.graphics.Color.HSVToColor(floatArrayOf(h, s, v)) and 0xFFFFFF

private fun opaque(rgb: Int) = Color(0xFF000000.toInt() or rgb)

/** One wide bar to drag along: the track shows what each position gives, the thumb what is chosen. */
@Composable
private fun MixerBar(
    track: List<Color>,
    fraction: Float,
    thumb: Color,
    onDrag: (Float) -> Unit,
    onDone: () -> Unit
) {
    val report by rememberUpdatedState(onDrag)
    val finish by rememberUpdatedState(onDone)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    // the thumb's centre travels between the rounded ends of the track
                    val inset = size.height / 2f
                    fun at(p: Offset) = report(((p.x - inset) / (size.width - 2 * inset)).coerceIn(0f, 1f))
                    val down = awaitFirstDown()
                    at(down.position)
                    drag(down.id) { change ->
                        at(change.position)
                        change.consume()
                    }
                    finish()
                }
            }
    ) {
        val r = size.height / 2f
        val trackHeight = size.height * 0.55f
        drawRoundRect(
            brush = Brush.horizontalGradient(track, startX = r, endX = size.width - r),
            topLeft = Offset(0f, (size.height - trackHeight) / 2f),
            size = Size(size.width, trackHeight),
            cornerRadius = CornerRadius(trackHeight / 2f)
        )
        val centre = Offset(r + fraction.coerceIn(0f, 1f) * (size.width - 2 * r), r)
        drawCircle(Color.Black.copy(alpha = 0.35f), r, centre)
        drawCircle(thumb, r - 3.dp.toPx(), centre)
        drawCircle(Color.White, r - 2.dp.toPx(), centre, style = Stroke(3.dp.toPx()))
    }
}

/**
 * Colour mixer made of wide bars that are easy to hit: the colour itself, how much white is
 * in it, and (with [showShade]) how dark it is. [onChange] is called while a bar is dragged,
 * about ten times a second and once more when the finger lifts, so the light can follow live.
 * Colours are 0xRRGGBB.
 */
@Composable
fun ColorMixer(
    color: Int,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    showShade: Boolean = false
) {
    val start = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(0xFF000000.toInt() or color, it) } }
    var hue by remember { mutableFloatStateOf(start[0]) }
    var sat by remember { mutableFloatStateOf(start[1]) }
    var value by remember { mutableFloatStateOf(start[2]) }
    var dragging by remember { mutableStateOf(false) }
    var lastSentAt by remember { mutableLongStateOf(0L) }
    var lastEmitted by remember { mutableIntStateOf(color) }

    // a colour that comes from outside (a swatch, the light) moves the bars, but not during a drag
    LaunchedEffect(color) {
        // right after a drag the light still reports the colours it passed through: ignore those
        val settling = SystemClock.uptimeMillis() - lastSentAt < 600
        if (!dragging && !settling && color != lastEmitted) {
            val hsv = FloatArray(3)
            android.graphics.Color.colorToHSV(0xFF000000.toInt() or color, hsv)
            if (hsv[1] > 0f) hue = hsv[0] // white and grey have no hue of their own: keep the bar where it is
            sat = hsv[1]
            value = hsv[2]
            lastEmitted = color
        }
    }

    fun mixed() = hsvToRgb(hue, sat, if (showShade) value else 1f)

    fun emit(final: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (final || now - lastSentAt >= 100) {
            lastSentAt = now
            lastEmitted = mixed()
            onChange(lastEmitted)
        }
    }

    val label = MaterialTheme.typography.labelMedium
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Colour", style = label, color = muted)
        MixerBar(
            track = (0..12).map { opaque(hsvToRgb(it * 30f % 360f, 1f, 1f)) },
            fraction = hue / 360f,
            thumb = opaque(hsvToRgb(hue, 1f, 1f)),
            onDrag = {
                dragging = true
                hue = it * 359.9f
                if (sat < 0.05f) sat = 1f // dragging the colour bar on white should give a colour
                emit(final = false)
            },
            onDone = { dragging = false; emit(final = true) }
        )
        Text("White  ·  Vivid", style = label, color = muted)
        MixerBar(
            track = listOf(Color.White, opaque(hsvToRgb(hue, 1f, 1f))),
            fraction = sat,
            thumb = opaque(hsvToRgb(hue, sat, 1f)),
            onDrag = {
                dragging = true
                sat = it
                emit(final = false)
            },
            onDone = { dragging = false; emit(final = true) }
        )
        if (showShade) {
            Text("Dark  ·  Bright", style = label, color = muted)
            MixerBar(
                track = listOf(Color.Black, opaque(hsvToRgb(hue, sat, 1f))),
                fraction = value,
                thumb = opaque(hsvToRgb(hue, sat, value)),
                onDrag = {
                    dragging = true
                    value = it
                    emit(final = false)
                },
                onDone = { dragging = false; emit(final = true) }
            )
        }
    }
}
