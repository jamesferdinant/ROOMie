package com.mediakraft.roomlights.ui.desk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mediakraft.roomlights.data.DeskLayout
import com.mediakraft.roomlights.data.LayoutGeometry
import com.mediakraft.roomlights.data.PointCm
import com.mediakraft.roomlights.data.StripPath
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.ui.components.IdentifyState
import com.mediakraft.roomlights.ui.components.SmoothedFrame
import com.mediakraft.roomlights.ui.components.drawLedDot
import com.mediakraft.roomlights.ui.components.drawLedZeroRing
import com.mediakraft.roomlights.ui.components.identifyColor
import kotlin.math.hypot

val DeskFillColor = Color(0xFF1E222B)
val DeskEdgeColor = Color(0xFF4A5160)
val FurnitureColor = Color(0xFF2C323E)
val StripLabelColor = Color(0xFFDDE2EA)

fun stripLabel(stripNumber: Int, config: StripConfig): String = config.label(stripNumber)

/** Maps top-view centimetres to canvas pixels. */
class TopViewTransform(val scale: Float, val origin: Offset) {
    fun toPx(p: PointCm) = Offset(origin.x + p.x * scale, origin.y + p.y * scale)
    fun toCm(o: Offset) = PointCm((o.x - origin.x) / scale, (o.y - origin.y) / scale)
}

/** Scales the desk (and every strip path) to fit the canvas with [padding] pixels around it. */
fun fitTopView(layout: DeskLayout, size: Size, padding: Float): TopViewTransform {
    val points = layout.outline() + layout.strips.values.flatMap { sp ->
        sp.parts().flatMap { part -> part.points.map { LayoutGeometry.topView(layout, part.surface, it) } }
    }
    val minX = points.minOf { it.x }
    val maxX = points.maxOf { it.x }
    val minY = points.minOf { it.y }
    val maxY = points.maxOf { it.y }
    val width = (maxX - minX).coerceAtLeast(1f)
    val height = (maxY - minY).coerceAtLeast(1f)
    val scale = minOf((size.width - 2 * padding) / width, (size.height - 2 * padding) / height).coerceAtLeast(0.1f)
    val origin = Offset(
        (size.width - width * scale) / 2f - minX * scale,
        (size.height - height * scale) / 2f - minY * scale
    )
    return TopViewTransform(scale, origin)
}

/** Desk outline with the monitor and shelf footprints. */
fun DrawScope.drawDeskTop(layout: DeskLayout, t: TopViewTransform, textMeasurer: TextMeasurer) {
    val outline = layout.outline().map { t.toPx(it) }
    val path = Path().apply {
        moveTo(outline[0].x, outline[0].y)
        for (i in 1 until outline.size) lineTo(outline[i].x, outline[i].y)
        close()
    }
    drawPath(path, DeskFillColor)
    drawPath(path, DeskEdgeColor, style = Stroke(width = 1.5.dp.toPx()))

    val small = TextStyle(color = Color(0xFF8A93A3), fontSize = 9.sp)
    layout.shelf?.let { shelf ->
        val topLeft = t.toPx(PointCm(shelf.xCm, 0f))
        val size = Size(shelf.widthCm * t.scale, shelf.depthCm * t.scale)
        drawRect(FurnitureColor, topLeft, size)
        drawRect(DeskEdgeColor, topLeft, size, style = Stroke(width = 1.dp.toPx()))
        drawText(textMeasurer.measure("shelf", small), topLeft = topLeft + Offset(4.dp.toPx(), 2.dp.toPx()))
    }
    layout.monitor?.let { monitor ->
        // seen from above a monitor is a thin bar a little in front of the back edge
        val y = layout.depthCm * 0.22f
        val topLeft = t.toPx(PointCm(monitor.xCm, y))
        val size = Size(monitor.widthCm * t.scale, (4f * t.scale).coerceAtLeast(3.dp.toPx()))
        drawRect(Color(0xFF3B4352), topLeft, size)
        drawRect(DeskEdgeColor, topLeft, size, style = Stroke(width = 1.dp.toPx()))
        drawText(textMeasurer.measure("monitor", small), topLeft = topLeft + Offset(4.dp.toPx(), size.height + 1.dp.toPx()))
    }
}

/**
 * One strip in top view: LED dots along the path, a ring on LED 0,
 * an arrow in the data direction and the strip's label.
 */
fun DrawScope.drawStripTop(
    layout: DeskLayout,
    path: StripPath,
    positions: List<PointCm>,
    t: TopViewTransform,
    label: String,
    textMeasurer: TextMeasurer,
    colorOf: (Int) -> Color
) {
    val parts = path.parts().filter { it.points.isNotEmpty() }
    val first = parts.firstOrNull() ?: return
    val ordered = (if (first.flipped) first.points.reversed() else first.points)
        .map { LayoutGeometry.topView(layout, first.surface, it) }
    if (ordered.size < 2) return
    val px = ordered.map { t.toPx(it) }

    // the path itself, faint: every part of the chain
    var totalCm = 0f
    for (part in parts) {
        val pts = part.points.map { LayoutGeometry.topView(layout, part.surface, it) }
        totalCm += LayoutGeometry.pathLengthCm(pts)
        for (i in 1 until pts.size) {
            drawLine(Color(0x33FFFFFF), t.toPx(pts[i - 1]), t.toPx(pts[i]), strokeWidth = 1.dp.toPx())
        }
    }

    // dots: as large as the spacing allows
    if (positions.isNotEmpty()) {
        val lengthPx = totalCm * t.scale
        val radius = (lengthPx / positions.size * 0.4f).coerceIn(1.5.dp.toPx(), 5.dp.toPx())
        positions.forEachIndexed { i, p -> drawLedDot(t.toPx(p), radius, colorOf(i)) }
        drawLedZeroRing(t.toPx(positions[0]), radius + 3.dp.toPx())
    }

    // label and arrow sit beside the first segment, on the side facing away from the desk centre
    val a = px[0]
    val b = px[1]
    val length = hypot(b.x - a.x, b.y - a.y)
    if (length < 1f) return
    val dir = Offset((b.x - a.x) / length, (b.y - a.y) / length)
    var normal = Offset(-dir.y, dir.x)
    val outline = layout.outline()
    val centre = t.toPx(PointCm(outline.map { it.x }.average().toFloat(), outline.map { it.y }.average().toFloat()))
    val mid = Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f)
    if ((mid.x - centre.x) * normal.x + (mid.y - centre.y) * normal.y < 0f) normal = -normal
    val side = normal * 14.dp.toPx()

    val text = if (positions.isEmpty()) "$label · Disabled (0 LEDs)" else label
    val measured = textMeasurer.measure(
        text,
        TextStyle(
            color = if (positions.isEmpty()) Color(0xFF8A93A3) else StripLabelColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    )
    val labelCentre = a + dir * (length * 0.5f) + side
    drawText(
        measured,
        topLeft = Offset(labelCentre.x - measured.size.width / 2f, labelCentre.y - measured.size.height / 2f)
    )

    if (positions.isNotEmpty()) {
        val arrowLength = minOf(length * 0.18f, 28.dp.toPx())
        val arrowStart = a + dir * (length * 0.06f) + side
        val arrowEnd = arrowStart + dir * arrowLength
        val head = 5.dp.toPx()
        val stroke = 1.5.dp.toPx()
        drawLine(StripLabelColor, arrowStart, arrowEnd, strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(StripLabelColor, arrowEnd, arrowEnd - dir * head + normal * (head * 0.6f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(StripLabelColor, arrowEnd, arrowEnd - dir * head - normal * (head * 0.6f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

/** LED positions of the desk strips, recomputed only when the layout or the LED counts change. */
@Composable
fun rememberDeskLedPositions(layout: DeskLayout, config: StripConfig): Map<Int, List<LayoutGeometry.ChainLed>> =
    remember(layout, config.len) {
        layout.strips.mapValues { (strip, path) ->
            LayoutGeometry.chainLeds(path, config.len.getOrElse(strip - 1) { 0 })
        }
    }

/** The LEDs of a (chained) strip seen from above. */
fun topViewLeds(layout: DeskLayout, leds: List<LayoutGeometry.ChainLed>): List<PointCm> =
    leds.map { LayoutGeometry.topView(layout, it.surface, it.p) }

/** Colour of one desk LED: the identify chase wins, then the live FRAME, then the flat STATE colour. */
fun deskLedColor(
    stripNumber: Int,
    index: Int,
    ledCount: Int,
    frame: SmoothedFrame,
    fallbackColor: Color,
    identify: IdentifyState
): Color =
    if (identify.strip == stripNumber) identifyColor(index, ledCount, identify.progress)
    else frame.color(stripNumber - 1, index) ?: fallbackColor

/** TOP view of the desk with its strips placed on it. */
@Composable
fun DeskPreview2D(
    layout: DeskLayout,
    config: StripConfig,
    frame: SmoothedFrame,
    fallbackColor: Color,
    identify: IdentifyState,
    modifier: Modifier = Modifier
) {
    val positions = rememberDeskLedPositions(layout, config)
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier.fillMaxSize()) {
        val t = fitTopView(layout, size, padding = 34.dp.toPx())
        drawDeskTop(layout, t, textMeasurer)
        // the light each strip throws on the desk and the wall, under the LEDs themselves
        for ((strip, _) in layout.strips) {
            val leds = topViewLeds(layout, positions[strip].orEmpty())
            drawStripGlow(leds, t) { i -> deskLedColor(strip, i, leds.size, frame, fallbackColor, identify) }
        }
        for ((strip, path) in layout.strips) {
            val leds = topViewLeds(layout, positions[strip].orEmpty())
            drawStripTop(layout, path, leds, t, stripLabel(strip, config), textMeasurer) { i ->
                deskLedColor(strip, i, leds.size, frame, fallbackColor, identify)
            }
        }
    }
}

/**
 * A soft pool of light around a strip: overlapping halos in the colours of its LEDs, added
 * on top of each other like real light. About two dozen halos per strip are enough.
 */
fun DrawScope.drawStripGlow(positions: List<PointCm>, t: TopViewTransform, colorOf: (Int) -> Color) {
    if (positions.isEmpty()) return
    val step = (positions.size / 24).coerceAtLeast(1)
    val radius = 46.dp.toPx()
    var i = step / 2
    while (i < positions.size) {
        val color = colorOf(i)
        val strength = maxOf(color.red, color.green, color.blue)
        if (strength > 0.03f) {
            val centre = t.toPx(positions[i])
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(color.copy(alpha = 0.26f * strength), color.copy(alpha = 0.10f * strength), color.copy(alpha = 0f)),
                    center = centre,
                    radius = radius
                ),
                radius = radius,
                center = centre,
                blendMode = BlendMode.Plus
            )
        }
        i += step
    }
}
