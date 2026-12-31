package com.mediakraft.roomlights.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.hypot

@Serializable
enum class DeskShape { RECT, L_LEFT, L_RIGHT, CORNER }

/**
 * Where a strip is stuck. Points are 2D, in the surface's own coordinates:
 * - the desk surfaces (top, undersides, edges, monitor back, shelf, wall): top view, (x along the desk, y from the back edge);
 * - [LEFT_WALL] / [RIGHT_WALL], a side wall beside the desk: (y from the back edge, height above the floor);
 * - [BACK_PLANE], the monitor / back wall plane: (x along the desk, height above the floor).
 */
@Serializable
enum class Surface {
    TOP_BACK_EDGE, TOP_FRONT_EDGE, FRONT_UNDERSIDE, REAR_UNDERSIDE,
    LEFT_EDGE, RIGHT_EDGE, MONITOR_BACK, SHELF_EDGE, WALL,
    LEFT_WALL, RIGHT_WALL, BACK_PLANE
}

/** Top view, centimetres. x runs along the desk width, y from the back edge (0) to the front. */
@Serializable
data class PointCm(val x: Float, val y: Float)

@Serializable
data class MonitorSpec(val widthCm: Float = 60f, val heightCm: Float = 35f, val xCm: Float = 40f)

@Serializable
data class ShelfSpec(val widthCm: Float = 80f, val depthCm: Float = 20f, val xCm: Float = 30f, val heightCm: Float = 30f)

@Serializable
data class StripPath(
    val surface: Surface,
    /** points[0] is LED 0, the data input end. */
    val points: List<PointCm>,
    val flipped: Boolean = false,
    /** LEDs on this part (null: an equal share of what is left); the last part always gets the rest. */
    val count: Int? = null,
    /** One data pin can feed several strips in a row (a chain): the strips that follow, each with its own place. */
    val more: List<StripPath> = emptyList()
) {
    /** This strip and the ones chained after it. */
    fun parts(): List<StripPath> = listOf(this) + more
}

@Serializable
data class DeskLayout(
    val shape: DeskShape = DeskShape.RECT,
    val widthCm: Float = 140f,
    val depthCm: Float = 70f,
    val heightCm: Float = 75f,
    /** L and corner desks only: how far the return reaches from the back edge, and how wide it is. */
    val lReturnLengthCm: Float? = null,
    val lReturnDepthCm: Float? = null,
    val monitor: MonitorSpec? = null,
    val shelf: ShelfSpec? = null,
    /** Side walls stand this far beyond the desk's ends, and this high. */
    val wallGapCm: Float = 30f,
    val wallHeightCm: Float = 160f,
    /** Key 3 = DESK 1, key 4 = DESK 2 (strip numbers of the protocol). */
    val strips: Map<Int, StripPath> = emptyMap()
) {
    companion object {
        const val DESK_1 = 3
        const val DESK_2 = 4
        const val DEFAULT_RETURN_LENGTH_CM = 140f
        const val DEFAULT_RETURN_DEPTH_CM = 60f

        val Default = DeskLayout(
            strips = mapOf(
                DESK_1 to StripPath(Surface.TOP_BACK_EDGE, listOf(PointCm(0f, 0f), PointCm(140f, 0f))),
                DESK_2 to StripPath(Surface.FRONT_UNDERSIDE, listOf(PointCm(0f, 70f), PointCm(140f, 70f)))
            )
        )

        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

        fun toJson(layout: DeskLayout): String = json.encodeToString(serializer(), layout)

        /** Returns null when the text is not a usable layout. */
        fun fromJson(text: String): DeskLayout? = try {
            json.decodeFromString(serializer(), text).takeIf { it.isValid() }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Where the [ordinal]-th desk strip (0-based) runs until the user draws it: the first along
     * the back edge, the second under the front edge, any further ones across the desk top.
     */
    fun defaultPath(ordinal: Int): StripPath = when (ordinal) {
        0 -> StripPath(Surface.TOP_BACK_EDGE, listOf(PointCm(0f, 0f), PointCm(widthCm, 0f)))
        1 -> StripPath(Surface.FRONT_UNDERSIDE, listOf(PointCm(0f, depthCm), PointCm(widthCm, depthCm)))
        else -> {
            val y = depthCm * (1 + (ordinal - 2) % 4) / 5f
            StripPath(Surface.TOP_FRONT_EDGE, listOf(PointCm(0f, y), PointCm(widthCm, y)))
        }
    }

    /**
     * This layout with exactly the DESK strips the light has ([numbers], in order): drawn paths
     * are kept, strips that were never drawn get their default path, all others are dropped.
     */
    fun withStrips(numbers: List<Int>): DeskLayout =
        copy(strips = numbers.mapIndexed { i, n -> n to (strips[n] ?: defaultPath(i)) }.toMap())

    fun isValid(): Boolean =
        widthCm in 20f..600f && depthCm in 20f..400f && heightCm in 20f..200f &&
            strips.values.all { path -> path.parts().all { part -> part.points.all { it.x.isFinite() && it.y.isFinite() } } }

    val returnLengthCm: Float get() = (lReturnLengthCm ?: DEFAULT_RETURN_LENGTH_CM).coerceAtLeast(depthCm + 10f)
    val returnDepthCm: Float get() = (lReturnDepthCm ?: DEFAULT_RETURN_DEPTH_CM).coerceIn(10f, widthCm - 10f)

    /** Desk top outline in top view, clockwise from the back-left corner. */
    fun outline(): List<PointCm> {
        val w = widthCm
        val d = depthCm
        val rl = returnLengthCm
        val rd = returnDepthCm
        return when (shape) {
            DeskShape.RECT -> listOf(PointCm(0f, 0f), PointCm(w, 0f), PointCm(w, d), PointCm(0f, d))
            DeskShape.L_LEFT -> listOf(
                PointCm(0f, 0f), PointCm(w, 0f), PointCm(w, d), PointCm(rd, d), PointCm(rd, rl), PointCm(0f, rl)
            )
            DeskShape.L_RIGHT -> listOf(
                PointCm(0f, 0f), PointCm(w, 0f), PointCm(w, rl), PointCm(w - rd, rl), PointCm(w - rd, d), PointCm(0f, d)
            )
            DeskShape.CORNER -> {
                val cut = minOf(20f, rl - d, w - rd) // diagonal inner corner
                listOf(
                    PointCm(0f, 0f), PointCm(w, 0f), PointCm(w, rl), PointCm(w - rd, rl),
                    PointCm(w - rd, d + cut), PointCm(w - rd - cut, d), PointCm(0f, d)
                )
            }
        }
    }
}

/** Pure geometry for strips: lengths, LED positions, snapping. */
object LayoutGeometry {
    val STANDARD_DENSITIES = listOf(30, 60, 144)

    fun pathLengthCm(points: List<PointCm>): Float {
        var total = 0f
        for (i in 1 until points.size) total += distance(points[i - 1], points[i])
        return total
    }

    fun distance(a: PointCm, b: PointCm): Float = hypot(b.x - a.x, b.y - a.y)

    /**
     * LED i sits at distance (i + 0.5) / N × L along the path,
     * measured from points[0], or from the last point when the path is flipped.
     */
    fun ledPositions(path: StripPath, ledCount: Int): List<PointCm> {
        if (ledCount <= 0 || path.points.isEmpty()) return emptyList()
        val points = if (path.flipped) path.points.reversed() else path.points
        if (points.size == 1) return List(ledCount) { points[0] }
        val total = pathLengthCm(points)
        val result = ArrayList<PointCm>(ledCount)
        var segment = 1
        var segmentStart = 0f
        var segmentLength = distance(points[0], points[1])
        for (i in 0 until ledCount) {
            val target = (i + 0.5f) / ledCount * total
            while (segment < points.size - 1 && target > segmentStart + segmentLength) {
                segmentStart += segmentLength
                segment++
                segmentLength = distance(points[segment - 1], points[segment])
            }
            val a = points[segment - 1]
            val b = points[segment]
            val f = if (segmentLength <= 0f) 0f else ((target - segmentStart) / segmentLength).coerceIn(0f, 1f)
            result += PointCm(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f)
        }
        return result
    }

    /** LEDs per metre, or null when the path has no length. */
    fun density(ledCount: Int, lengthCm: Float): Float? =
        if (lengthCm <= 0f) null else ledCount / (lengthCm / 100f)

    /** True when the density is not within ±15 % of a standard strip (30, 60 or 144 LED/m). */
    fun isUnusualDensity(density: Float): Boolean =
        STANDARD_DENSITIES.none { abs(density - it) <= it * 0.15f }

    /** "60 LEDs · 1.40 m · 43 LED/m" */
    fun stripInfo(ledCount: Int, lengthCm: Float): String {
        val metres = String.format(java.util.Locale.US, "%.2f", lengthCm / 100f)
        val perMetre = density(ledCount, lengthCm)?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "–"
        return "$ledCount LEDs · $metres m · $perMetre LED/m"
    }

    /**
     * Snaps a tapped point to the desk outline: corners win, then the nearest point on an edge.
     * Points further than [radiusCm] from the outline are left where they are.
     */
    fun snapToOutline(p: PointCm, outline: List<PointCm>, radiusCm: Float = 4f): PointCm {
        if (outline.isEmpty()) return p
        val corner = outline.minByOrNull { distance(p, it) }!!
        if (distance(p, corner) <= radiusCm) return corner
        var best = p
        var bestDistance = Float.MAX_VALUE
        for (i in outline.indices) {
            val candidate = nearestOnSegment(p, outline[i], outline[(i + 1) % outline.size])
            val d = distance(p, candidate)
            if (d < bestDistance) {
                bestDistance = d
                best = candidate
            }
        }
        return if (bestDistance <= radiusCm) best else p
    }

    fun nearestOnSegment(p: PointCm, a: PointCm, b: PointCm): PointCm {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared == 0f) return a
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lengthSquared).coerceIn(0f, 1f)
        return PointCm(a.x + dx * t, a.y + dy * t)
    }

    // ---------------------------------------------------------------- chains (one pin, several strips)

    /** LEDs on each part of a chain: set counts first, an equal share where none is set, the rest on the last part. */
    fun splitCounts(path: StripPath, ledCount: Int): List<Int> {
        val parts = path.parts().filter { it.points.isNotEmpty() }
        var left = ledCount.coerceAtLeast(0)
        return parts.mapIndexed { i, part ->
            val c = when {
                i == parts.lastIndex -> left
                part.count != null -> part.count.coerceIn(0, left)
                else -> left / (parts.size - i)
            }
            left -= c
            c
        }
    }

    /** One LED of a chain: the surface of its part and its place there. */
    data class ChainLed(val surface: Surface, val p: PointCm)

    /** Every LED along the chain; LED 0 is the first LED of the first part. */
    fun chainLeds(path: StripPath, ledCount: Int): List<ChainLed> {
        val parts = path.parts().filter { it.points.isNotEmpty() }
        val counts = splitCounts(path, ledCount)
        return parts.indices.flatMap { i -> ledPositions(parts[i], counts[i]).map { ChainLed(parts[i].surface, it) } }
    }

    // ---------------------------------------------------------------- the room in 3D

    /** A point in the room, centimetres: x along the desk, z up from the floor, d from the back edge towards the chair. */
    data class World(val x: Float, val z: Float, val d: Float)

    const val MONITOR_DEPTH_CM = 8f
    const val UNDER_DROP_CM = 4f

    /** A point of a surface -> the room. */
    fun toWorld(layout: DeskLayout, surface: Surface, p: PointCm): World {
        val h = layout.heightCm
        return when (surface) {
            Surface.TOP_BACK_EDGE, Surface.TOP_FRONT_EDGE -> World(p.x, h, p.y)
            Surface.FRONT_UNDERSIDE, Surface.REAR_UNDERSIDE -> World(p.x, h - UNDER_DROP_CM, p.y)
            Surface.LEFT_EDGE, Surface.RIGHT_EDGE -> World(p.x, h - 2f, p.y)
            Surface.MONITOR_BACK -> World(p.x, h + 8f + (layout.monitor?.heightCm ?: 35f) / 2f, p.y)
            Surface.SHELF_EDGE -> World(p.x, h + (layout.shelf?.heightCm ?: 30f), p.y)
            Surface.WALL -> World(p.x, h + 35f, 0f)
            Surface.LEFT_WALL -> World(-layout.wallGapCm, p.y, p.x)
            Surface.RIGHT_WALL -> World(layout.widthCm + layout.wallGapCm, p.y, p.x)
            Surface.BACK_PLANE -> World(p.x, p.y, MONITOR_DEPTH_CM)
        }
    }

    /** A point of a surface seen from above: (x, d). */
    fun topView(layout: DeskLayout, surface: Surface, p: PointCm): PointCm =
        toWorld(layout, surface, p).let { PointCm(it.x, it.d) }

    /** The plane a surface lies in: axis (0 = x, 1 = z, 2 = d) and its value there. */
    fun planeOf(layout: DeskLayout, surface: Surface): Pair<Int, Float> = when (surface) {
        Surface.LEFT_WALL -> 0 to -layout.wallGapCm
        Surface.RIGHT_WALL -> 0 to layout.widthCm + layout.wallGapCm
        Surface.BACK_PLANE -> 2 to MONITOR_DEPTH_CM
        else -> 1 to toWorld(layout, surface, PointCm(0f, 0f)).z
    }

    /** A point on a surface's plane (x, z, d) -> the surface's own coordinates. */
    fun fromPlane(surface: Surface, w: World): PointCm = when (surface) {
        Surface.LEFT_WALL, Surface.RIGHT_WALL -> PointCm(w.d, w.z)
        Surface.BACK_PLANE -> PointCm(w.x, w.z)
        else -> PointCm(w.x, w.d)
    }

    /** The part of a surface that exists: x range and y range in its own coordinates. */
    fun surfaceRect(layout: DeskLayout, surface: Surface): List<Float> = when (surface) {
        Surface.LEFT_WALL, Surface.RIGHT_WALL -> listOf(0f, layout.depthCm, 0f, layout.wallHeightCm)
        Surface.BACK_PLANE -> listOf(-20f, layout.widthCm + 20f, 0f, layout.wallHeightCm)
        else -> listOf(0f, layout.widthCm, 0f, layout.depthCm)
    }

    /** Ready-made places for a surface: name and path in the surface's own coordinates. */
    fun presets(layout: DeskLayout, surface: Surface): List<Pair<String, List<PointCm>>> {
        val (a0, a1, b0, b1) = surfaceRect(layout, surface)
        return when (surface) {
            Surface.LEFT_WALL, Surface.RIGHT_WALL -> listOf(
                "Up the wall, front" to listOf(PointCm(a1, b0), PointCm(a1, b1)),
                "Up the wall, back" to listOf(PointCm(a0, b0), PointCm(a0, b1)),
                "Along the top" to listOf(PointCm(a0, b1), PointCm(a1, b1)),
                "At table height" to listOf(PointCm(a0, layout.heightCm), PointCm(a1, layout.heightCm)),
                "Along the floor" to listOf(PointCm(a0, b0), PointCm(a1, b0))
            )
            Surface.BACK_PLANE -> {
                val m = layout.monitor
                val l = m?.xCm ?: (layout.widthCm / 2f - 30f)
                val r = l + (m?.widthCm ?: 60f)
                val bot = layout.heightCm + 8f
                val top = bot + (m?.heightCm ?: 35f)
                listOf(
                    "Monitor top" to listOf(PointCm(l, top), PointCm(r, top)),
                    "Monitor bottom" to listOf(PointCm(l, bot), PointCm(r, bot)),
                    "Monitor left" to listOf(PointCm(l, bot), PointCm(l, top)),
                    "Monitor right" to listOf(PointCm(r, bot), PointCm(r, top)),
                    "Around the monitor" to listOf(PointCm(l, bot), PointCm(l, top), PointCm(r, top), PointCm(r, bot), PointCm(l, bot))
                )
            }
            else -> listOf(
                "Back edge" to listOf(PointCm(a0, b0), PointCm(a1, b0)),
                "Front edge" to listOf(PointCm(a0, b1), PointCm(a1, b1)),
                "Left edge" to listOf(PointCm(a0, b0), PointCm(a0, b1)),
                "Right edge" to listOf(PointCm(a1, b0), PointCm(a1, b1)),
                "Around the table" to listOf(PointCm(a0, b0), PointCm(a1, b0), PointCm(a1, b1), PointCm(a0, b1), PointCm(a0, b0))
            )
        }
    }

    /** Snaps a point on a surface to its corners and edges, else a 0.5 cm grid; always kept on the surface. */
    fun snapOn(layout: DeskLayout, surface: Surface, p: PointCm, radius: Float): PointCm {
        val (a0, a1, b0, b1) = surfaceRect(layout, surface)
        val a = p.x.coerceIn(a0, a1)
        val b = p.y.coerceIn(b0, b1)
        val corners = listOf(PointCm(a0, b0), PointCm(a1, b0), PointCm(a1, b1), PointCm(a0, b1))
        val corner = corners.minByOrNull { distance(PointCm(a, b), it) }!!
        if (distance(PointCm(a, b), corner) <= radius) return corner
        fun grid(v: Float) = Math.round(v * 2f) / 2f
        val sa = when { abs(a - a0) <= radius -> a0; abs(a - a1) <= radius -> a1; else -> grid(a) }
        val sb = when { abs(b - b0) <= radius -> b0; abs(b - b1) <= radius -> b1; else -> grid(b) }
        return PointCm(sa, sb)
    }

    /** The points of a part moved by (da, db), kept on the surface. */
    fun translated(layout: DeskLayout, part: StripPath, orig: List<PointCm>, da: Float, db: Float): List<PointCm> {
        if (orig.isEmpty()) return orig
        val (a0, a1, b0, b1) = surfaceRect(layout, part.surface)
        val ca = da.coerceIn(a0 - orig.minOf { it.x }, a1 - orig.maxOf { it.x })
        val cb = db.coerceIn(b0 - orig.minOf { it.y }, b1 - orig.maxOf { it.y })
        val ra = Math.round(ca * 2f) / 2f
        val rb = Math.round(cb * 2f) / 2f
        return orig.map { PointCm(it.x + ra, it.y + rb) }
    }
}
