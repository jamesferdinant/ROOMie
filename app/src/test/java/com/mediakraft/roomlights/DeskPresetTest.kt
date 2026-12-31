package com.mediakraft.roomlights

import com.mediakraft.roomlights.data.DeskPreset
import com.mediakraft.roomlights.data.StripEffect
import com.mediakraft.roomlights.protocol.MessageParser
import com.mediakraft.roomlights.protocol.Msg
import com.mediakraft.roomlights.protocol.Rgb
import com.mediakraft.roomlights.protocol.StripFx
import com.mediakraft.roomlights.protocol.StripInfo
import com.mediakraft.roomlights.protocol.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeskPresetTest {
    private val desk1 = StripInfo(3, 27, 60, Zone.DESK, false)
    private val desk2 = StripInfo(4, 32, 55, Zone.DESK, false, Rgb(0, 255, 0))

    @Test
    fun presetSetsTheEffectAndEachStripsOwnColour() {
        val preset = DeskPreset(1, "Movie", effectId = 7, color = 0x0078FF, brightness = 40, speed = 10, intensity = 80, stripColors = mapOf(3 to 0xFF0050))
        assertEquals(
            listOf(
                "DESK_COLOR 0 120 255", "DESK_EFFECT aurora", "DESK_BRIGHTNESS 40", "DESK_SPEED 10", "DESK_INTENSITY 80",
                "STRIP_COLOR 3 255 0 80", // DESK 1 gets its own colour
                "STRIP_COLOR 4 OFF",      // DESK 2 had one and runs the effect again
                "DESK_ON"
            ),
            preset.commands(listOf(desk1, desk2))
        )
    }

    @Test
    fun stripsThatAlreadyMatchAreLeftAlone() {
        val preset = DeskPreset(1, "Work", color = 0xFFEBD2, stripColors = mapOf(4 to 0x00FF00))
        val commands = preset.commands(listOf(desk1, desk2))
        assertTrue(commands.none { it.startsWith("STRIP_COLOR") })
        assertTrue(commands.none { it.startsWith("DESK_EFFECT") }) // static: DESK_COLOR is enough
        // firmware 3.0 has no per-strip colour
        assertTrue(DeskPreset(2, "x", stripColors = mapOf(3 to 1)).commands(emptyList()).none { it.startsWith("STRIP_COLOR") })
    }

    @Test
    fun eachStripCanRunItsOwnEffect() {
        val preset = DeskPreset(
            1, "Split", effectId = 7,
            stripColors = mapOf(4 to 0x00FF00),
            stripEffects = mapOf(3 to StripEffect(5, 40, 70), 4 to StripEffect(1, 20, 60))
        )
        val fireAlready = desk1.copy(fx = StripFx(5, 40, 70))
        val commands = preset.commands(listOf(fireAlready, desk2))
        assertTrue("STRIP_FX 4 breathing 20 60" in commands)
        assertTrue(commands.none { it.startsWith("STRIP_FX 3") })   // already running fire
        assertTrue(commands.none { it.startsWith("STRIP_COLOR") })  // DESK 2 is green already

        // a strip that had its own effect and should follow the desk again
        assertTrue("STRIP_FX 3 OFF" in DeskPreset(2, "Plain").commands(listOf(fireAlready)))
        // firmware 3.1 has no STRIP_FX
        assertTrue(preset.commands(listOf(desk1, desk2), canStripFx = false).none { it.startsWith("STRIP_FX") })
    }

    @Test
    fun configReportsEachStripsOwnEffect() {
        val line = "CONFIG|LEN=40,40,60,55,0,0,0,0|REV=0,0,0,1,0,0,0,0|MAX=150|PIN=25,26,27,32,0,0,0,0" +
            "|ZONE=B,B,D,D,-,-,-,-|COL=-,-,-,00FF00,-,-,-,-|FX=-,-,5:40:70,-,-,-,-,-"
        val config = (MessageParser.parse(line) as Msg.Config).config
        assertEquals(StripFx(5, 40, 70), config.strips.first { it.number == 3 }.fx)
        assertEquals(null, config.strips.first { it.number == 4 }.fx)
    }

    @Test
    fun presetsSurviveSavingAndBrokenTextGivesNone() {
        val presets = listOf(
            DeskPreset(1, "Movie", 7, 0x0078FF, 40, 10, 80, mapOf(3 to 0xFF0050), mapOf(4 to StripEffect(5, 40, 70))),
            DeskPreset(2, "Work")
        )
        // a preset saved before strips could have their own effect still loads
        assertEquals(1, DeskPreset.listFromJson("""[{"id":9,"name":"Old","stripColors":{"3":255}}]""").size)
        assertEquals(presets, DeskPreset.listFromJson(DeskPreset.listToJson(presets)))
        assertEquals(emptyList<DeskPreset>(), DeskPreset.listFromJson("not json"))
    }
}
