package com.mediakraft.roomlights.ui.desk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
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
import com.mediakraft.roomlights.data.Surface
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.ui.components.IdentifyState
import com.mediakraft.roomlights.ui.components.drawLedDot
import com.mediakraft.roomlights.ui.components.drawLedZeroRing
import com.mediakraft.roomlights.ui.components.identifyColor
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Fixed colours for the strips in the editor, where the live colours do not matter. */
val EditorStripColors = listOf(
    Color(0xFF5CA8FF), Color(0xFFA47CFF), Color(0xFF5CE0B8), Color(0xFFFFB547),
    Color(0xFFFF7C9C), Color(0xFFB8E05C), Color(0xFF7CE0FF), Color(0xFFE0A47C)
)

/** The orbit camera of the editor: drag to turn, pinch to zoom, or jump to a standard view. */
class EditorCamera {
    var yaw by mutableFloatStateOf(DEFAULT_YAW)
    var pitch by mutableFloatStateOf(DEFAULT_PITCH)
    var zoom by mutableFloatStateOf(1f)

    fun view(name: String) {
        when (name) {
            "Front" -> { yaw = 0f; pitch = 0f }
            "Top" -> { yaw = 0f; pitch = 89f }
            "Left" -> { yaw = -90f; pitch = 0f }
            "Right" -> { yaw = 90f; pitch = 0f }
            else -> { yaw = DEFAULT_YAW; pitch = DEFAULT_PITCH }
        }
    }

    companion object {
        const val DEFAULT_YAW = -28f
        const val DEFAULT_PITCH = 24f
        val VIEWS = listOf("3D", "Front", "Top", "Left", "Right")
    }
}

/** Vectors in room coordinates (x, z, d) as float triples. */
private typealias V = FloatArray

private fun v(x: Float, y: Float, z: Float): V = floatArrayOf(x, y, z)
private operator fun V.minus(o: V) = v(this[0] - o[0], this[1] - o[1], this[2] - o[2])
private fun V.dot(o: V) = this[0] * o[0] + this[1] * o[1] + this[2] * o[2]
private fun V.cross(o: V) = v(this[1] * o[2] - this[2] * o[1], this[2] * o[0] - this[0] * o[2], this[0] * o[1] - this[1] * o[0])
private fun V.unit(): V {
    val n = sqrt(dot(this)).coerceAtLeast(1e-6f)
    return v(this[0] / n, this[1] / n, this[2] / n)
}

private class Cam(
    target: V,
    yawDeg: Float,
    pitchDeg: Float,
    dist: Float,
    private val focal: Float,
    private val cx: Float,
    private val cy: Float
) {
    private val pos: V
    private val f: V
    private val r: V
    private val u: V

    init {
        val yaw = Math.toRadians(yawDeg.toDouble())
        val pitch = Math.toRadians(pitchDeg.toDouble())
        pos = v(
            target[0] + dist * (sin(yaw) * cos(pitch)).toFloat(),
            target[1] + dist * sin(pitch).toFloat(),
            target[2] + dist * (cos(yaw) * cos(pitch)).toFloat()
        )
        f = (target - pos).unit()
        r = f.cross(v(0f, 1f, 0f)).unit()
        u = r.cross(f)
    }

    /** Screen position and distance along the view direction. */
    fun project(w: LayoutGeometry.World): Triple<Float, Float, Float> {
        val p = v(w.x, w.z, w.d) - pos
        val zc = p.dot(f).coerceAtLeast(1f)
        return Triple(cx + focal * p.dot(r) / zc, cy - focal * p.dot(u) / zc, zc)
    }

    fun offset(w: LayoutGeometry.World): Offset = project(w).let { Offset(it.first, it.second) }

    /** Pixels per centimetre at a point. */
    fun scaleAt(w: LayoutGeometry.World): Float = focal / project(w).third

    /** Where the ray through a screen position meets the plane (axis 0 = x, 1 = z, 2 = d) at value; null if it doesn't. */
    fun hitPlane(o: Offset, axis: Int, value: Float): LayoutGeometry.World? {
        val dir = (f.let { v(it[0], it[1], it[2]) }).let {
            v(
                it[0] + (o.x - cx) / focal * r[0] - (o.y - cy) / focal * u[0],
                it[1] + (o.x - cx) / focal * r[1] - (o.y - cy) / focal * u[1],
                it[2] + (o.x - cx) / focal * r[2] - (o.y - cy) / focal * u[2]
            )
        }.unit()
        if (abs(dir[axis]) < 1e-3f) return null
        val t = (value - pos[axis]) / dir[axis]
        if (t <= 0f) return null
        return LayoutGeometry.World(pos[0] + dir[0] * t, pos[1] + dir[1] * t, pos[2] + dir[2] * t)
    }
}

private class Poly(val depth: Float, val pts: List<Offset>, val fill: Color?, val edge: Color?, val edgeWidth: Float)

private enum class Mode { NONE, ORBIT, MOVE, HANDLE, ZOOM }

/**
 * The desk and the room around it in 3D. Tap a strip to select it, drag it to move it, drag a handle to move one
 * point, drag empty space to turn the room, pinch to zoom. While drawing, a tap places a point on the strip's surface.
 */
@Composable
fun RoomEditor3D(
    layout: DeskLayout,
    config: StripConfig,
    camera: EditorCamera,
    selStrip: Int?,
    selPart: Int,
    drawing: Boolean,
    draft: List<PointCm>,
    draftSurface: Surface,
    identify: IdentifyState,
    onSelect: (strip: Int, part: Int) -> Unit,
    onPartPoints: (strip: Int, part: Int, points: List<PointCm>, final: Boolean) -> Unit,
    onAddPoint: (PointCm) -> Unit,
    modifier: Modifier = Modifier
) {
    val layoutNow by rememberUpdatedState(layout)
    val selStripNow by rememberUpdatedState(selStrip)
    val selPartNow by rememberUpdatedState(selPart)
    val drawingNow by rememberUpdatedState(drawing)
    val draftSurfaceNow by rememberUpdatedState(draftSurface)
    val textMeasurer = rememberTextMeasurer()
    val accent = MaterialTheme.colorScheme.primary
    val touchSlop = LocalViewConfiguration.current.touchSlop

    fun camFor(size: Size, l: DeskLayout): Cam {
        val used = l.strips.values.flatMap { it.parts() }.map { it.surface }
        val walls = used.any { it == Surface.LEFT_WALL || it == Surface.RIGHT_WALL }
        val x0 = if (walls) -l.wallGapCm else 0f
        val x1 = l.widthCm + if (walls) l.wallGapCm else 0f
        val span = maxOf(x1 - x0, l.depthCm * 1.3f, 80f)
        return Cam(
            target = v((x0 + x1) / 2f, l.heightCm * 0.55f + 12f, l.depthCm / 2f),
            yawDeg = camera.yaw,
            pitchDeg = camera.pitch,
            dist = span * 1.6f / camera.zoom,
            focal = size.minDimension * 1.15f,
            cx = size.width / 2f,
            cy = size.height / 2f
        )
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val size = Size(this.size.width.toFloat(), this.size.height.toFloat())
                    val start = down.position
                    val hitRadius = 24.dp.toPx()
                    var last = start
                    var moved = false
                    var mode = Mode.NONE
                    var prevDist = 0f

                    // what is under the finger?
                    var moveOrig: List<PointCm> = emptyList()
                    var moveStart: PointCm? = null
                    var handleIndex = -1
                    var moveStrip = -1
                    var movePart = -1

                    fun planePoint(o: Offset, l: DeskLayout, surface: Surface): PointCm? {
                        val (axis, value) = LayoutGeometry.planeOf(l, surface)
                        val c = camFor(size, l)
                        val w = c.hitPlane(o, axis, value) ?: return null
                        return LayoutGeometry.fromPlane(surface, w)
                    }

                    fun partAt(o: Offset): Pair<Int, Int>? {
                        val l = layoutNow
                        val c = camFor(size, l)
                        var best: Triple<Float, Int, Int>? = null
                        for ((strip, path) in l.strips) {
                            path.parts().forEachIndexed { pi, part ->
                                if (part.points.isEmpty()) return@forEachIndexed
                                val pr = part.points.map { c.offset(LayoutGeometry.toWorld(l, part.surface, it)) }
                                var d = if (pr.size == 1) hypot(pr[0].x - o.x, pr[0].y - o.y)
                                else (1 until pr.size).minOf { segDist(o, pr[it - 1], pr[it]) }
                                if (strip == selStripNow && pi == selPartNow) d -= 8f
                                if (d <= hitRadius && (best == null || d < best!!.first)) best = Triple(d, strip, pi)
                            }
                        }
                        return best?.let { it.second to it.third }
                    }

                    fun handleAt(o: Offset): Int {
                        val l = layoutNow
                        val s = selStripNow ?: return -1
                        val part = l.strips[s]?.parts()?.getOrNull(selPartNow) ?: return -1
                        val c = camFor(size, l)
                        part.points.forEachIndexed { i, p ->
                            val q = c.offset(LayoutGeometry.toWorld(l, part.surface, p))
                            if (hypot(q.x - o.x, q.y - o.y) <= hitRadius) return i
                        }
                        return -1
                    }

                    if (!drawingNow) {
                        val hi = handleAt(start)
                        if (hi >= 0) {
                            mode = Mode.HANDLE
                            handleIndex = hi
                            moveStrip = selStripNow!!
                            movePart = selPartNow
                        } else {
                            val hp = partAt(start)
                            if (hp != null) {
                                onSelect(hp.first, hp.second)
                                val part = layoutNow.strips[hp.first]?.parts()?.getOrNull(hp.second)
                                if (part != null) {
                                    mode = Mode.MOVE
                                    moveStrip = hp.first
                                    movePart = hp.second
                                    moveOrig = part.points
                                    moveStart = planePoint(start, layoutNow, part.surface)
                                }
                            }
                        }
                    }
                    if (mode == Mode.NONE) mode = Mode.ORBIT

                    do {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val a = pressed[0].position
                            val b = pressed[1].position
                            val dist = hypot(a.x - b.x, a.y - b.y)
                            if (prevDist > 0f) camera.zoom = (camera.zoom * dist / prevDist).coerceIn(0.4f, 6f)
                            prevDist = dist
                            mode = Mode.ZOOM
                            moved = true
                            event.changes.forEach { it.consume() }
                        } else if (pressed.size == 1) {
                            prevDist = 0f
                            val pos = pressed[0].position
                            if (!moved && hypot(pos.x - start.x, pos.y - start.y) > touchSlop) moved = true
                            if (moved && mode != Mode.ZOOM) {
                                val l = layoutNow
                                when (mode) {
                                    Mode.ORBIT -> {
                                        camera.yaw = ((camera.yaw - (pos.x - last.x) * 0.4f) + 540f) % 360f - 180f
                                        camera.pitch = (camera.pitch + (pos.y - last.y) * 0.4f).coerceIn(-5f, 89f)
                                    }
                                    Mode.MOVE -> {
                                        val part = l.strips[moveStrip]?.parts()?.getOrNull(movePart)
                                        val p0 = moveStart
                                        if (part != null && p0 != null) {
                                            val p = planePoint(pos, l, part.surface)
                                            if (p != null) {
                                                onPartPoints(moveStrip, movePart,
                                                    LayoutGeometry.translated(l, part, moveOrig, p.x - p0.x, p.y - p0.y), false)
                                            }
                                        }
                                    }
                                    Mode.HANDLE -> {
                                        val part = l.strips[moveStrip]?.parts()?.getOrNull(movePart)
                                        if (part != null) {
                                            val p = planePoint(pos, l, part.surface)
                                            if (p != null) {
                                                val c = camFor(size, l)
                                                val w = LayoutGeometry.toWorld(l, part.surface, p)
                                                val radius = 10f / c.scaleAt(w).coerceAtLeast(1e-3f)
                                                val snapped = LayoutGeometry.snapOn(l, part.surface, p, radius)
                                                val pts = part.points.toMutableList()
                                                if (handleIndex in pts.indices) pts[handleIndex] = snapped
                                                onPartPoints(moveStrip, movePart, pts, false)
                                            }
                                        }
                                    }
                                    else -> {}
                                }
                            }
                            last = pos
                            if (moved) pressed[0].consume()
                        }
                    } while (event.changes.any { it.pressed })

                    if (!moved) {
                        // a tap: place a point while drawing
                        if (drawingNow) {
                            val l = layoutNow
                            val surface = draftSurfaceNow
                            val p = planePoint(start, l, surface)
                            if (p != null) {
                                val c = camFor(size, l)
                                val w = LayoutGeometry.toWorld(l, surface, p)
                                val radius = 10f / c.scaleAt(w).coerceAtLeast(1e-3f)
                                onAddPoint(LayoutGeometry.snapOn(l, surface, p, radius))
                            }
                        }
                    } else if ((mode == Mode.MOVE || mode == Mode.HANDLE) && moveStrip >= 0) {
                        val part = layoutNow.strips[moveStrip]?.parts()?.getOrNull(movePart)
                        if (part != null) onPartPoints(moveStrip, movePart, part.points, true)
                    }
                }
            }
    ) {
        val cam = camFor(size, layout)
        drawScene(layout, cam, selStrip, selPart, accent)
        drawStrips(layout, config, cam, selStrip, selPart, identify, accent, textMeasurer)
        if (drawing && draft.isNotEmpty()) {
            val px = draft.map { cam.offset(LayoutGeometry.toWorld(layout, draftSurface, it)) }
            for (i in 1 until px.size) drawLine(Color(0xFFFFB547), px[i - 1], px[i], strokeWidth = 2.dp.toPx())
            px.forEach { drawCircle(Color(0xFFFFB547), 4.dp.toPx(), it) }
            drawLedZeroRing(px[0], 9.dp.toPx())
            drawText(
                textMeasurer.measure("LED 0", TextStyle(color = Color.White, fontSize = 10.sp)),
                topLeft = px[0] + Offset(10.dp.toPx(), -16.dp.toPx())
            )
        }
    }
}

private fun segDist(p: Offset, a: Offset, b: Offset): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val l2 = dx * dx + dy * dy
    val t = if (l2 == 0f) 0f else (((p.x - a.x) * dx + (p.y - a.y) * dy) / l2).coerceIn(0f, 1f)
    return hypot(p.x - (a.x + dx * t), p.y - (a.y + dy * t))
}

private fun DrawScope.drawScene(layout: DeskLayout, cam: Cam, selStrip: Int?, selPart: Int, accent: Color) {
    val w = layout.widthCm
    val d = layout.depthCm
    val h = layout.heightCm
    val g = layout.wallGapCm
    val wh = layout.wallHeightCm
    val sel = selStrip?.let { layout.strips[it]?.parts()?.getOrNull(selPart)?.surface }
    fun W(x: Float, z: Float, dd: Float) = LayoutGeometry.World(x, z, dd)
    fun poly(pts: List<LayoutGeometry.World>, fill: Color?, edge: Color? = null, edgeWidth: Float = 1f): Poly {
        val pr = pts.map { cam.project(it) }
        return Poly(pr.map { it.third }.average().toFloat(), pr.map { Offset(it.first, it.second) }, fill, edge, edgeWidth)
    }

    val polys = ArrayList<Poly>()
    val x0 = -g - 25f
    val x1 = w + g + 25f
    polys += poly(listOf(W(x0, 0f, 0f), W(x1, 0f, 0f), W(x1, 0f, d + 45f), W(x0, 0f, d + 45f)), Color(0xFF0D0F14))
    polys += poly(listOf(W(x0, 0f, 0f), W(x1, 0f, 0f), W(x1, wh, 0f), W(x0, wh, 0f)), Color(0xFF15181F))
    for ((surface, x) in listOf(Surface.LEFT_WALL to -g, Surface.RIGHT_WALL to w + g)) {
        val on = sel == surface
        polys += poly(
            listOf(W(x, 0f, 0f), W(x, wh, 0f), W(x, wh, d), W(x, 0f, d)), Color(0xFF11141A),
            if (on) accent else DeskEdgeColor, if (on) 2.dp.toPx() else 1.dp.toPx()
        )
    }
    // the desk: top (its real outline), thin edge below, legs
    val outline = layout.outline()
    val topOn = sel == Surface.TOP_BACK_EDGE || sel == Surface.TOP_FRONT_EDGE
    polys += poly(outline.map { W(it.x, h - 3f, it.y) }, Color(0xFF171A21))
    polys += poly(outline.map { W(it.x, h, it.y) }, DeskFillColor, if (topOn) accent else DeskEdgeColor, if (topOn) 2.dp.toPx() else 1.dp.toPx())
    for (corner in outline) {
        polys += poly(
            listOf(W(corner.x - 1.5f, 0f, corner.y), W(corner.x + 1.5f, 0f, corner.y), W(corner.x + 1.5f, h - 3f, corner.y), W(corner.x - 1.5f, h - 3f, corner.y)),
            Color(0xFF1B1F27)
        )
    }
    layout.shelf?.let { s ->
        val y = h + s.heightCm
        polys += poly(
            listOf(W(s.xCm, y, 0f), W(s.xCm + s.widthCm, y, 0f), W(s.xCm + s.widthCm, y, s.depthCm), W(s.xCm, y, s.depthCm)),
            FurnitureColor, DeskEdgeColor
        )
    }
    layout.monitor?.let { m ->
        val md = LayoutGeometry.MONITOR_DEPTH_CM
        val on = sel == Surface.BACK_PLANE
        polys += poly(
            listOf(W(m.xCm, h + 8f, md), W(m.xCm + m.widthCm, h + 8f, md), W(m.xCm + m.widthCm, h + 8f + m.heightCm, md), W(m.xCm, h + 8f + m.heightCm, md)),
            Color(0xFF0A0B0E), if (on) accent else DeskEdgeColor, if (on) 2.dp.toPx() else 1.dp.toPx()
        )
    }
    polys.sortByDescending { it.depth }
    for (p in polys) {
        val path = Path().apply {
            moveTo(p.pts[0].x, p.pts[0].y)
            for (i in 1 until p.pts.size) lineTo(p.pts[i].x, p.pts[i].y)
            close()
        }
        if (p.fill != null) drawPath(path, p.fill)
        if (p.edge != null) drawPath(path, p.edge, style = Stroke(width = p.edgeWidth))
    }

    // the surface of the selected part, outlined (the ones that are not already outlined above)
    if (sel != null && sel != Surface.TOP_BACK_EDGE && sel != Surface.TOP_FRONT_EDGE &&
        sel != Surface.LEFT_WALL && sel != Surface.RIGHT_WALL
    ) {
        val (a0, a1, b0, b1) = LayoutGeometry.surfaceRect(layout, sel)
        val corners = listOf(PointCm(a0, b0), PointCm(a1, b0), PointCm(a1, b1), PointCm(a0, b1)).map {
            cam.offset(LayoutGeometry.toWorld(layout, sel, it))
        }
        val path = Path().apply {
            moveTo(corners[0].x, corners[0].y)
            for (i in 1 until 4) lineTo(corners[i].x, corners[i].y)
            close()
        }
        drawPath(path, accent, style = Stroke(width = 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
    }
}

private fun DrawScope.drawStrips(
    layout: DeskLayout,
    config: StripConfig,
    cam: Cam,
    selStrip: Int?,
    selPart: Int,
    identify: IdentifyState,
    accent: Color,
    textMeasurer: androidx.compose.ui.text.TextMeasurer
) {
    val order = layout.strips.keys.sorted()
    for (strip in order.sortedBy { it == selStrip }) {
        val path = layout.strips[strip] ?: continue
        val parts = path.parts()
        val color = EditorStripColors[order.indexOf(strip) % EditorStripColors.size]
        val selected = strip == selStrip
        val count = config.len.getOrElse(strip - 1) { 0 }
        val chain = LayoutGeometry.chainLeds(path, count)
        var prevEnd: Offset? = null
        var offset = 0
        val counts = LayoutGeometry.splitCounts(path, count)
        var drawn = 0
        parts.forEachIndexed { pi, part ->
            if (part.points.isEmpty()) return@forEachIndexed
            val current = selected && pi == selPart
            val px = part.points.map { cam.offset(LayoutGeometry.toWorld(layout, part.surface, it)) }
            val line = if (selected) color else color.copy(alpha = 0.45f)
            for (i in 1 until px.size) {
                drawLine(line, px[i - 1], px[i], strokeWidth = (if (current) 4.dp else if (selected) 3.dp else 2.dp).toPx(), cap = StrokeCap.Round)
            }
            val n = counts.getOrElse(drawn) { 0 }
            drawn++
            for (i in 0 until n) {
                val led = chain.getOrNull(offset + i) ?: break
                val w = LayoutGeometry.toWorld(layout, led.surface, led.p)
                val o = cam.offset(w)
                val radius = (1.0f * cam.scaleAt(w)).coerceIn(1.5.dp.toPx(), 4.5.dp.toPx())
                val c = if (identify.strip == strip) identifyColor(offset + i, chain.size, identify.progress) else color
                drawLedDot(o, radius, c)
            }
            if (n > 0) {
                val first = chain[offset]
                val o = cam.offset(LayoutGeometry.toWorld(layout, first.surface, first.p))
                if (pi == 0) {
                    drawLedZeroRing(o, 8.dp.toPx())
                    drawText(
                        textMeasurer.measure(stripLabel(strip, config), TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)),
                        topLeft = o + Offset(10.dp.toPx(), -18.dp.toPx())
                    )
                } else {
                    drawText(
                        textMeasurer.measure("part ${pi + 1}", TextStyle(color = color, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)),
                        topLeft = o + Offset(8.dp.toPx(), -16.dp.toPx())
                    )
                    prevEnd?.let {
                        drawLine(color.copy(alpha = 0.7f), it, o, strokeWidth = 1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
                    }
                }
                val last = chain[offset + n - 1]
                prevEnd = cam.offset(LayoutGeometry.toWorld(layout, last.surface, last.p))
            }
            offset += n
            if (current) {
                for (o in px) {
                    drawCircle(Color.White, 6.dp.toPx(), o)
                    drawCircle(accent, 6.dp.toPx(), o, style = Stroke(width = 2.dp.toPx()))
                }
            }
        }
    }
}
