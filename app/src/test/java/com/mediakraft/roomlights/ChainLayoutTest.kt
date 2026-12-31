package com.mediakraft.roomlights

import com.mediakraft.roomlights.data.DeskLayout
import com.mediakraft.roomlights.data.LayoutGeometry
import com.mediakraft.roomlights.data.PointCm
import com.mediakraft.roomlights.data.StripPath
import com.mediakraft.roomlights.data.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChainLayoutTest {
    private val layout = DeskLayout()

    private fun chain(): StripPath = StripPath(
        Surface.TOP_BACK_EDGE, listOf(PointCm(0f, 0f), PointCm(140f, 0f)), count = 20,
        more = listOf(StripPath(Surface.LEFT_WALL, listOf(PointCm(70f, 0f), PointCm(70f, 160f))))
    )

    @Test
    fun counts_split_along_the_chain_and_add_up() {
        assertEquals(listOf(20, 25), LayoutGeometry.splitCounts(chain(), 45))
        assertEquals(listOf(22, 23), LayoutGeometry.splitCounts(chain().copy(count = null), 45))
        assertEquals(45, LayoutGeometry.chainLeds(chain(), 45).size)
    }

    @Test
    fun leds_keep_the_surface_of_their_part() {
        val leds = LayoutGeometry.chainLeds(chain(), 45)
        assertTrue(leds.take(20).all { it.surface == Surface.TOP_BACK_EDGE })
        assertTrue(leds.drop(20).all { it.surface == Surface.LEFT_WALL })
    }

    @Test
    fun side_wall_points_are_depth_and_height() {
        val w = LayoutGeometry.toWorld(layout, Surface.LEFT_WALL, PointCm(40f, 100f))
        assertEquals(-layout.wallGapCm, w.x, 0.001f)
        assertEquals(100f, w.z, 0.001f)
        assertEquals(40f, w.d, 0.001f)
        val r = LayoutGeometry.toWorld(layout, Surface.RIGHT_WALL, PointCm(10f, 20f))
        assertEquals(layout.widthCm + layout.wallGapCm, r.x, 0.001f)
    }

    @Test
    fun a_point_on_a_surface_round_trips_through_its_plane() {
        for (surface in listOf(Surface.TOP_BACK_EDGE, Surface.FRONT_UNDERSIDE, Surface.LEFT_WALL, Surface.RIGHT_WALL, Surface.BACK_PLANE)) {
            val p = PointCm(33f, 12f)
            val back = LayoutGeometry.fromPlane(surface, LayoutGeometry.toWorld(layout, surface, p))
            assertEquals(surface.name, p.x, back.x, 0.001f)
            assertEquals(surface.name, p.y, back.y, 0.001f)
        }
    }

    @Test
    fun moving_a_part_keeps_it_on_its_surface() {
        val part = chain().more.first()
        val moved = LayoutGeometry.translated(layout, part, part.points, 500f, -500f)
        val (_, depthMax, zMin, _) = LayoutGeometry.surfaceRect(layout, part.surface)
        assertTrue(moved.all { it.x <= depthMax + 0.001f && it.y >= zMin - 0.001f })
    }

    @Test
    fun chained_layouts_survive_json() {
        val saved = layout.copy(strips = mapOf(3 to chain()))
        val back = DeskLayout.fromJson(DeskLayout.toJson(saved))
        assertNotNull(back)
        assertEquals(saved, back)
        assertEquals(Surface.LEFT_WALL, back!!.strips.getValue(3).more.first().surface)
    }

    @Test
    fun old_layout_files_still_load() {
        val old = """{"widthCm":140,"depthCm":70,"heightCm":75,"strips":{"3":{"surface":"TOP_BACK_EDGE","points":[{"x":0,"y":0},{"x":140,"y":0}]}}}"""
        val layout = DeskLayout.fromJson(old)
        assertNotNull(layout)
        assertEquals(1, layout!!.strips.getValue(3).parts().size)
    }
}
