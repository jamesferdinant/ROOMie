package com.mediakraft.roomlights

import com.mediakraft.roomlights.data.DeskLayout
import com.mediakraft.roomlights.data.DeskShape
import com.mediakraft.roomlights.data.LayoutGeometry
import com.mediakraft.roomlights.data.MonitorSpec
import com.mediakraft.roomlights.data.PointCm
import com.mediakraft.roomlights.data.StripPath
import com.mediakraft.roomlights.data.Surface
import org.junit.Assert.*
import org.junit.Test

class LayoutTest {
    private fun assertPoint(expectedX: Float, expectedY: Float, actual: PointCm) {
        assertEquals(expectedX, actual.x, 0.001f)
        assertEquals(expectedY, actual.y, 0.001f)
    }

    @Test
    fun defaultLayoutPlacesBothDeskStrips() {
        val layout = DeskLayout.Default
        assertEquals(DeskShape.RECT, layout.shape)
        assertEquals(140f, layout.widthCm)
        assertEquals(70f, layout.depthCm)
        assertEquals(75f, layout.heightCm)

        val desk1 = layout.strips.getValue(3)
        assertEquals(Surface.TOP_BACK_EDGE, desk1.surface)
        assertEquals(listOf(PointCm(0f, 0f), PointCm(140f, 0f)), desk1.points)

        val desk2 = layout.strips.getValue(4)
        assertEquals(Surface.FRONT_UNDERSIDE, desk2.surface)
        assertEquals(listOf(PointCm(0f, 70f), PointCm(140f, 70f)), desk2.points)
    }

    @Test
    fun ledsAreSpacedAlongTheLineStartingHalfAStepIn() {
        val path = StripPath(Surface.TOP_BACK_EDGE, listOf(PointCm(0f, 0f), PointCm(140f, 0f)))
        val leds = LayoutGeometry.ledPositions(path, 4)
        assertEquals(4, leds.size)
        // (i + 0.5) / 4 × 140
        assertPoint(17.5f, 0f, leds[0])
        assertPoint(52.5f, 0f, leds[1])
        assertPoint(87.5f, 0f, leds[2])
        assertPoint(122.5f, 0f, leds[3])
    }

    @Test
    fun flippedPathStartsFromTheLastPoint() {
        val path = StripPath(Surface.TOP_BACK_EDGE, listOf(PointCm(0f, 0f), PointCm(140f, 0f)), flipped = true)
        val leds = LayoutGeometry.ledPositions(path, 4)
        assertPoint(122.5f, 0f, leds[0])
        assertPoint(17.5f, 0f, leds[3])
    }

    @Test
    fun ledsFollowCorners() {
        // 100 cm along the back, then 50 cm down the right side: 150 cm in total
        val path = StripPath(Surface.TOP_BACK_EDGE, listOf(PointCm(0f, 0f), PointCm(100f, 0f), PointCm(100f, 50f)))
        assertEquals(150f, LayoutGeometry.pathLengthCm(path.points), 0.001f)
        val leds = LayoutGeometry.ledPositions(path, 3)
        assertPoint(25f, 0f, leds[0])
        assertPoint(75f, 0f, leds[1])
        assertPoint(100f, 25f, leds[2])
    }

    @Test
    fun noLedsMeansNoPositions() {
        val path = DeskLayout.Default.strips.getValue(3)
        assertTrue(LayoutGeometry.ledPositions(path, 0).isEmpty())
    }

    @Test
    fun densityWarningOnlyAwayFromStandardStrips() {
        // 60 LEDs on 1 m is a 60 LED/m strip
        assertEquals(60f, LayoutGeometry.density(60, 100f)!!, 0.001f)
        assertFalse(LayoutGeometry.isUnusualDensity(60f))
        assertFalse(LayoutGeometry.isUnusualDensity(30f * 1.15f))
        assertFalse(LayoutGeometry.isUnusualDensity(144f * 0.86f))
        assertTrue(LayoutGeometry.isUnusualDensity(43f)) // 60 LEDs on the default 1.40 m path
        assertTrue(LayoutGeometry.isUnusualDensity(100f))
        assertNull(LayoutGeometry.density(60, 0f))
        assertEquals("60 LEDs · 1.40 m · 43 LED/m", LayoutGeometry.stripInfo(60, 140f))
    }

    @Test
    fun tapsSnapToCornersThenEdges() {
        val outline = DeskLayout.Default.outline()
        // near the back-right corner
        assertPoint(140f, 0f, LayoutGeometry.snapToOutline(PointCm(138f, 2.5f), outline))
        // near the front edge, away from corners
        assertPoint(60f, 70f, LayoutGeometry.snapToOutline(PointCm(60f, 67f), outline))
        // in the middle of the desk: left alone
        assertPoint(60f, 35f, LayoutGeometry.snapToOutline(PointCm(60f, 35f), outline))
    }

    @Test
    fun outlinesMatchTheShape() {
        assertEquals(4, DeskLayout().outline().size)
        val left = DeskLayout(shape = DeskShape.L_LEFT, lReturnLengthCm = 150f, lReturnDepthCm = 60f).outline()
        assertEquals(6, left.size)
        assertTrue(PointCm(0f, 150f) in left)
        assertTrue(PointCm(60f, 150f) in left)
        val right = DeskLayout(shape = DeskShape.L_RIGHT, lReturnLengthCm = 150f, lReturnDepthCm = 60f).outline()
        assertTrue(PointCm(140f, 150f) in right)
        assertTrue(PointCm(80f, 150f) in right)
        assertEquals(7, DeskLayout(shape = DeskShape.CORNER).outline().size)
    }

    @Test
    fun layoutSurvivesJson() {
        val layout = DeskLayout(
            shape = DeskShape.L_RIGHT,
            widthCm = 160f,
            lReturnLengthCm = 150f,
            lReturnDepthCm = 55f,
            monitor = MonitorSpec(widthCm = 70f),
            strips = mapOf(
                3 to StripPath(Surface.MONITOR_BACK, listOf(PointCm(40f, 15f), PointCm(110f, 15f)), flipped = true),
                4 to StripPath(Surface.RIGHT_EDGE, listOf(PointCm(160f, 0f), PointCm(160f, 150f)))
            )
        )
        assertEquals(layout, DeskLayout.fromJson(DeskLayout.toJson(layout)))
        assertNull(DeskLayout.fromJson("not json"))
        assertNull(DeskLayout.fromJson("""{"widthCm": -5}"""))
    }

    @Test
    fun layoutFollowsTheDeskStripsOfTheLight() {
        val drawn = StripPath(Surface.WALL, listOf(PointCm(1f, 2f), PointCm(3f, 4f)))
        val saved = DeskLayout.Default.copy(strips = DeskLayout.Default.strips + (4 to drawn))

        // strip 3 left the desk, strips 5 and 7 are new: 4 keeps its drawing, the new ones get default paths
        val layout = saved.withStrips(listOf(4, 5, 7))
        assertEquals(setOf(4, 5, 7), layout.strips.keys)
        assertEquals(drawn, layout.strips[4])
        assertEquals(saved.defaultPath(1), layout.strips[5])
        assertEquals(saved.defaultPath(2), layout.strips[7])
        assertTrue(layout.isValid())
        assertTrue(saved.withStrips(emptyList()).strips.isEmpty())
    }
}