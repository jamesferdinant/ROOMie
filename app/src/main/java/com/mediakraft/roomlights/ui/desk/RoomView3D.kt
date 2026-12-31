package com.mediakraft.roomlights.ui.desk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.DeskLayout
import com.mediakraft.roomlights.data.LayoutGeometry
import com.mediakraft.roomlights.data.PointCm
import com.mediakraft.roomlights.data.Surface
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.ui.components.IdentifyState
import com.mediakraft.roomlights.ui.components.SmoothedFrame
import com.mediakraft.roomlights.ui.components.drawLedDot
import kotlin.math.cos
import kotlin.math.sin

private const val DEFAULT_YAW = -24f
private const val DEFAULT_PITCH = 22f
private const val DEFAULT_ZOOM = 1f

/** A point in the room, centimetres: x along the wall, y up from the floor, z out from the wall. */
private class Vec3(val x: Float, val y: Float, val z: Float)

private class Projected(val offset: Offset, val scale: Float)

/** Orbit camera looking at the middle of the desk. */
private class Camera(
    private val target: Vec3,
    yawDeg: Float,
    pitchDeg: Float,
    private val distance: Float,
    private val focal: Float,
    private val centre: Offset
) {
    private val cosYaw = cos(Math.toRadians(yawDeg.toDouble())).toFloat()
    private val sinYaw = sin(Math.toRadians(yawDeg.toDouble())).toFloat()
    private val cosPitch = cos(Math.toRadians(pitchDeg.toDouble())).toFloat()
    private val sinPitch = sin(Math.toRadians(pitchDeg.toDouble())).toFloat()

    fun project(p: Vec3): Projected {
        val x = p.x - target.x
        val y = p.y - target.y
        val z = p.z - target.z
        val x1 = x * cosYaw - z * sinYaw
        val z1 = x * sinYaw + z * cosYaw
        val y2 = y * cosPitch - z1 * sinPitch
        val z2 = y * sinPitch + z1 * cosPitch
        val depth = (distance - z2).coerceAtLeast(distance * 0.1f)
        val s = focal / depth
        return Projected(Offset(centre.x + x1 * s, centre.y - y2 * s), s)
    }
}

/** Where a top-view point of a strip sits in the room, depending on the surface it is stuck to. */
private fun ledWorld(surface: Surface, p: PointCm, layout: DeskLayout): Vec3 =
    LayoutGeometry.toWorld(layout, surface, p).let { Vec3(it.x, it.z, it.d) }

/** Light from these surfaces mostly lands on the back wall; from the others on the floor (or a side wall). */
private fun lightsWall(surface: Surface) = when (surface) {
    Surface.TOP_BACK_EDGE, Surface.REAR_UNDERSIDE, Surface.MONITOR_BACK, Surface.SHELF_EDGE, Surface.WALL,
    Surface.BACK_PLANE -> true
    else -> false
}

private fun DrawScope.fillQuad(camera: Camera, corners: List<Vec3>, color: Color, edge: Color? = null) {
    val pts = corners.map { camera.project(it).offset }
    val path = Path().apply {
        moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
        close()
    }
    drawPath(path, color)
    if (edge != null) drawPath(path, edge, style = Stroke(width = 1.dp.toPx()))
}

/**
 * ROOM view: the desk as a box in front of the back wall, LEDs placed in 3D and
 * a soft pool of light on the wall or floor for each of them. Drag to orbit, pinch to zoom.
 */
@Composable
fun RoomView3D(
    layout: DeskLayout,
    config: StripConfig,
    frame: SmoothedFrame,
    fallbackColor: Color,
    identify: IdentifyState,
    modifier: Modifier = Modifier
) {
    val positions = rememberDeskLedPositions(layout, config)
    var yaw by remember { mutableFloatStateOf(DEFAULT_YAW) }
    var pitch by remember { mutableFloatStateOf(DEFAULT_PITCH) }
    var zoom by remember { mutableFloatStateOf(DEFAULT_ZOOM) }

    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        yaw = (yaw + pan.x * 0.25f).coerceIn(-80f, 80f)
                        pitch = (pitch + pan.y * 0.2f).coerceIn(4f, 75f)
                        zoom = (zoom * gestureZoom).coerceIn(0.5f, 3f)
                    }
                }
        ) {
            val w = layout.widthCm
            val d = layout.depthCm
            val h = layout.heightCm
            val outline = layout.outline()
            val maxZ = outline.maxOf { it.y }
            val span = maxOf(w, maxZ, h * 1.4f)
            val camera = Camera(
                target = Vec3(w / 2f, h * 0.75f, maxZ / 2f),
                yawDeg = yaw,
                pitchDeg = pitch,
                distance = span * 2.6f,
                focal = size.minDimension * 1.25f * zoom,
                centre = Offset(size.width / 2f, size.height / 2f)
            )

            // room: floor and back wall
            val margin = 90f
            fillQuad(
                camera,
                listOf(Vec3(-margin, 0f, 0f), Vec3(w + margin, 0f, 0f), Vec3(w + margin, 0f, maxZ + 160f), Vec3(-margin, 0f, maxZ + 160f)),
                Color(0xFF0D0F14)
            )
            fillQuad(
                camera,
                listOf(Vec3(-margin, 0f, 0f), Vec3(w + margin, 0f, 0f), Vec3(w + margin, h + 150f, 0f), Vec3(-margin, h + 150f, 0f)),
                Color(0xFF15181F)
            )
            // side walls, when a strip is stuck to one
            val used = layout.strips.values.flatMap { it.parts() }.map { it.surface }.toSet()
            for ((surface, x) in listOf(Surface.LEFT_WALL to -layout.wallGapCm, Surface.RIGHT_WALL to w + layout.wallGapCm)) {
                if (surface !in used) continue
                fillQuad(
                    camera,
                    listOf(Vec3(x, 0f, 0f), Vec3(x, layout.wallHeightCm, 0f), Vec3(x, layout.wallHeightCm, maxZ), Vec3(x, 0f, maxZ)),
                    Color(0xFF12151B), DeskEdgeColor
                )
            }

            // light pools, added on top of each other
            for ((strip, _) in layout.strips) {
                val leds = positions[strip].orEmpty()
                if (leds.isEmpty()) continue
                val step = maxOf(1, leds.size / 24)
                for (i in leds.indices step step) {
                    val color = deskLedColor(strip, i, leds.size, frame, fallbackColor, identify)
                    val brightness = maxOf(color.red, color.green, color.blue)
                    if (brightness < 0.03f) continue
                    val surface = leds[i].surface
                    val onWall = lightsWall(surface)
                    val led = ledWorld(surface, leds[i].p, layout)
                    val sideWall = surface == Surface.LEFT_WALL || surface == Surface.RIGHT_WALL
                    val pool = when {
                        sideWall -> led
                        onWall -> Vec3(led.x, led.y, 0f)
                        else -> Vec3(led.x, 0f, led.z)
                    }
                    val projected = camera.project(pool)
                    val radius = 42f * projected.scale
                    // a circle on the floor is seen as an ellipse, flatter the lower the camera
                    val squash = if (onWall || sideWall) 1f else sin(Math.toRadians(pitch.toDouble())).toFloat().coerceAtLeast(0.15f)
                    scale(scaleX = 1f, scaleY = squash, pivot = projected.offset) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(color.copy(alpha = 0.20f * brightness), Color.Transparent),
                                center = projected.offset,
                                radius = radius
                            ),
                            radius = radius,
                            center = projected.offset,
                            blendMode = BlendMode.Plus
                        )
                    }
                }
            }

            // desk: legs, then the top
            for (corner in outline) {
                drawLine(
                    Color(0xFF2A2F3A),
                    camera.project(Vec3(corner.x, 0f, corner.y)).offset,
                    camera.project(Vec3(corner.x, h, corner.y)).offset,
                    strokeWidth = 2.dp.toPx()
                )
            }
            fillQuad(camera, outline.map { Vec3(it.x, h - 3f, it.y) }, Color(0xFF171A21))
            fillQuad(camera, outline.map { Vec3(it.x, h, it.y) }, DeskFillColor, DeskEdgeColor)

            layout.shelf?.let { shelf ->
                val y = h + shelf.heightCm
                fillQuad(
                    camera,
                    listOf(
                        Vec3(shelf.xCm, y, 0f), Vec3(shelf.xCm + shelf.widthCm, y, 0f),
                        Vec3(shelf.xCm + shelf.widthCm, y, shelf.depthCm), Vec3(shelf.xCm, y, shelf.depthCm)
                    ),
                    FurnitureColor, DeskEdgeColor
                )
            }
            layout.monitor?.let { monitor ->
                val z = d * 0.22f
                fillQuad(
                    camera,
                    listOf(
                        Vec3(monitor.xCm, h + 8f, z), Vec3(monitor.xCm + monitor.widthCm, h + 8f, z),
                        Vec3(monitor.xCm + monitor.widthCm, h + 8f + monitor.heightCm, z), Vec3(monitor.xCm, h + 8f + monitor.heightCm, z)
                    ),
                    Color(0xFF0A0B0E), DeskEdgeColor
                )
            }

            // the LEDs themselves
            for ((strip, _) in layout.strips) {
                val leds = positions[strip].orEmpty()
                leds.forEachIndexed { i, led ->
                    val projected = camera.project(ledWorld(led.surface, led.p, layout))
                    val radius = (1.1f * projected.scale).coerceIn(1.dp.toPx(), 4.dp.toPx())
                    drawLedDot(projected.offset, radius, deskLedColor(strip, i, leds.size, frame, fallbackColor, identify))
                }
            }
        }

        TextButton(
            onClick = { yaw = DEFAULT_YAW; pitch = DEFAULT_PITCH; zoom = DEFAULT_ZOOM },
            modifier = Modifier.align(Alignment.BottomEnd)
        ) {
            Text("Reset view")
        }
    }
}
