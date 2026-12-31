package com.mediakraft.roomlights

import com.mediakraft.roomlights.data.StripPower
import org.junit.Assert.*
import org.junit.Test

class StripPowerTest {
    @Test
    fun offIsZeroLengthAndOnRestoresTheRememberedLength() {
        val power = StripPower()
        assertTrue(power.observe(listOf(40, 40, 60, 55)))
        assertEquals("STRIP_LEN 3 0", power.command(3, on = false))

        // the light now reports DESK 1 as empty: the old length must not be forgotten
        assertFalse(power.observe(listOf(40, 40, 0, 55)))
        assertEquals("STRIP_LEN 3 60", power.command(3, on = true))
        assertEquals("STRIP_LEN 1 40", power.command(1, on = true))
    }

    @Test
    fun unknownLengthFallsBackTo30() {
        val power = StripPower()
        power.observe(listOf(40, 0, 60, 55))
        assertEquals("STRIP_LEN 2 30", power.command(2, on = true))
    }

    @Test
    fun lengthsSurviveSaving() {
        val power = StripPower()
        power.observe(listOf(12, 34, 56, 78))
        assertEquals(listOf(12, 34, 56, 78), StripPower.parse(power.toCsv()))
        assertNull(StripPower.parse("1,2"))
        assertNull(StripPower.parse(null))
    }
}
