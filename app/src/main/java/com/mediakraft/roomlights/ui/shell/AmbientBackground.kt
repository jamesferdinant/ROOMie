package com.mediakraft.roomlights.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.mediakraft.roomlights.ui.theme.BgColor
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What the room shows when no light is on: two faint cool glows, so the app is never flat black. */
private val IdleBed = Color(0xFF2A3350)
private val IdleDesk = Color(0xFF1A2E55)

private fun DrawScope.glow(color: Color, strength: Float, center: Offset, radius: Float) {
    if (strength <= 0.01f) return
    drawCircle(
        brush = Brush.radialGradient(
            listOf(color.copy(alpha = strength), color.copy(alpha = strength * 0.35f), color.copy(alpha = 0f)),
            center = center,
            radius = radius
        ),
        radius = radius,
        center = center
    )
}

/**
 * The room behind the app. The bed light glows from below and the desk light (or the two ends
 * of the mood it plays) from above, in their real colours; the glows drift a little and blend
 * slowly when the lights change. A colour's alpha says how strongly that light is on;
 * fully transparent means off.
 */
@Composable
fun AmbientBackground(
    bed: Color = Color.Transparent,
    deskA: Color = Color.Transparent,
    deskB: Color = Color.Transparent
) {
    val anyOn = bed.alpha > 0.02f || deskA.alpha > 0.02f || deskB.alpha > 0.02f
    val bedGlow by animateColorAsState(if (anyOn) bed else IdleBed.copy(alpha = 0.55f), tween(1400), label = "bed")
    val deskGlowA by animateColorAsState(if (anyOn) deskA else IdleDesk.copy(alpha = 0.55f), tween(1400), label = "deskA")
    val deskGlowB by animateColorAsState(if (anyOn) deskB else Color.Transparent, tween(1400), label = "deskB")

    val drift by rememberInfiniteTransition(label = "drift").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(28_000, easing = LinearEasing), RepeatMode.Restart),
        label = "phase"
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(BgColor)
        val a = drift * 2f * PI.toFloat()
        val w = size.width
        val h = size.height
        fun solid(c: Color) = c.copy(alpha = 1f)

        glow(solid(deskGlowA), deskGlowA.alpha * 0.42f, Offset(w * (0.78f + 0.06f * cos(a)), h * (0.16f + 0.04f * sin(a))), w * 0.95f)
        glow(solid(deskGlowB), deskGlowB.alpha * 0.36f, Offset(w * (0.12f + 0.06f * sin(a)), h * (0.34f + 0.05f * cos(a))), w * 0.80f)
        glow(solid(bedGlow), bedGlow.alpha * 0.40f, Offset(w * (0.28f + 0.07f * cos(a + 2f)), h * (0.88f + 0.03f * sin(a + 2f))), w * 1.00f)

        // the edges fall away into the dark, which keeps text readable over any colour
        drawRect(Brush.verticalGradient(listOf(Color(0x66000000), Color.Transparent, Color(0x99000000))))
    }
}
