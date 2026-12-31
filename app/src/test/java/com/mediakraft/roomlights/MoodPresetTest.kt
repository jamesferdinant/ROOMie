package com.mediakraft.roomlights

import com.mediakraft.roomlights.bluetooth.DemoTransport
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.data.MoodEffect
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.data.MoodRender
import com.mediakraft.roomlights.protocol.MessageParser
import com.mediakraft.roomlights.protocol.Msg
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class MoodPresetTest {
    private val sunset = MoodPreset(1, "Sunset", listOf(0xFF6B35, 0xFF3D81, 0x6C2BD9), 65, 4000, MoodEffect.GRADIENT.wire, 50, 100)

    @Test
    fun aMoodIsTwoShortCommandLines() {
        assertEquals(
            listOf("MOOD_COLORS FF6B35 FF3D81 6C2BD9", "MOOD_PLAY 2 gradient 65 4000 50 100"),
            sunset.commands()
        )
        // the longest mood there can be still fits one command line each
        val longest = MoodPreset(65534, "x", List(6) { 0xFFFFFF }, 100, 60000, MoodEffect.BREATHING.wire, 100, 100)
        assertTrue(longest.commands().all { it.length <= LightingRepository.MAX_COMMAND_LENGTH })
        assertTrue(longest.wireId in 1..65535)
    }

    @Test
    fun presetsSurviveSavingAndLoading() {
        val saved = MoodPreset.listToJson(MoodPreset.Defaults)
        assertEquals(MoodPreset.Defaults, MoodPreset.listFromJson(saved))
        assertEquals(emptyList<MoodPreset>(), MoodPreset.listFromJson("not json"))
        // an effect this version does not know falls back instead of losing the preset
        assertEquals(MoodEffect.FADE, sunset.copy(effect = "from_the_future").moodEffect)
    }

    @Test
    fun stateReportsThePlayingMood() {
        val playing = MessageParser.parse("STATE|BED=1,255,120,50,40,3000,40|DESK=1,0,120,255,60,7,20,70|VERSION=7|MOOD=2") as Msg.State
        assertEquals(sunset.wireId, playing.state.moodId)
        assertEquals(false, playing.state.moodBed)
        // firmware 3.5 also says whether the bed plays the mood
        val both = MessageParser.parse("STATE|BED=1,255,120,50,40,3000,40|DESK=1,0,120,255,60,7,20,70|VERSION=9|MOOD=2|MOODBED=1") as Msg.State
        assertEquals(2, both.state.moodId)
        assertEquals(true, both.state.moodBed)
        // firmware before 3.3 does not send MOOD
        val old = MessageParser.parse("STATE|BED=1,255,120,50,40,3000,40|DESK=1,0,120,255,60,7,20,70|VERSION=6") as Msg.State
        assertEquals(0, old.state.moodId)
    }

    @Test
    fun gradientRunsFromTheFirstColourToTheLast() {
        val leds = MoodRender.frame(sunset, 40, timeSec = 0.0, level = 1.0)
        assertEquals(0xFF6B35, leds.first())
        assertEquals(0x6C2BD9, leds.last())
        // neighbours never jump: every channel moves by a few steps at most
        for (i in 1 until leds.size) {
            for (shift in listOf(16, 8, 0)) {
                val step = Math.abs(((leds[i] shr shift) and 0xFF) - ((leds[i - 1] shr shift) and 0xFF))
                assertTrue("LED $i jumps by $step", step <= 12)
            }
        }
    }

    @Test
    fun fadeMovesThroughTheColoursWithoutJumping() {
        val fade = sunset.copy(effect = MoodEffect.FADE.wire, speed = 100)
        var last = MoodRender.frame(fade, 1, 0.0, 1.0)[0]
        assertEquals(0xFF6B35, last)
        var t = 0.0
        while (t < 3.0) { // more than one full round at speed 100, in 60 fps steps
            t += 1.0 / 60
            val now = MoodRender.frame(fade, 1, t, 1.0)[0]
            for (shift in listOf(16, 8, 0)) {
                val step = Math.abs(((now shr shift) and 0xFF) - ((last shr shift) and 0xFF))
                assertTrue("jump of $step at $t s", step <= 8)
            }
            last = now
        }
    }

    @Test
    fun runningLightsAreBandsInTheColoursOfTheMoodWithDarkGapsBetween() {
        val running = MoodPreset(12, "Running Lights", listOf(0x00B4FF, 0xFF2D95, 0xFFC800), 70, 1000, MoodEffect.RUNNING.wire, 55, 100)
        val leds = MoodRender.frame(running, 60, timeSec = 1.0, level = 1.0)
        fun peak(c: Int) = maxOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
        assertTrue("some LEDs are lit: ${leds.map(::peak)}", leds.any { peak(it) > 200 })
        assertTrue("some LEDs are dark", leds.any { peak(it) < 20 })
        // red is strongest in the pink and yellow bands, blue in the cyan ones
        assertTrue(leds.any { peak(it) > 200 && (it shr 16) and 0xFF > it and 0xFF })
        assertTrue(leds.any { peak(it) > 200 && it and 0xFF > (it shr 16) and 0xFF })
        // and they move
        assertTrue(!leds.contentEquals(MoodRender.frame(running, 60, timeSec = 1.2, level = 1.0)))
    }

    @Test
    fun theLiveFramesOfTheSimulatedLightShowTheMoodOnTheDeskStrips() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        repo.setTransport(DemoTransport(backgroundScope, Random(1)))
        advanceTimeBy(1500)
        val running = MoodPreset(12, "Running Lights", listOf(0x00B4FF, 0xFF2D95, 0xFFC800), 70, 1000, MoodEffect.RUNNING.wire, 55, 100)
        for (cmd in running.commands()) assertTrue(repo.send(cmd))
        advanceTimeBy(2000)

        val frame = repo.currentFrame.value!!
        val desk = frame.strips[2].map { it and 0xFFFFFF }
        assertTrue("the desk strip shows more than one colour: ${desk.distinct().size}", desk.distinct().size > 5)
        val bed = frame.strips[0].map { it and 0xFFFFFF }
        assertEquals("the bed keeps its own single colour", 1, bed.distinct().size)

        // leaving a preview tab stops the frames, coming back starts them again
        repo.setStreaming(false)
        advanceTimeBy(1000)
        repo.setStreaming(true)
        assertTrue(repo.send("MOOD_BED 1"))
        advanceTimeBy(1000)
        val seq = repo.currentFrame.value!!.seq
        advanceTimeBy(1000)
        val later = repo.currentFrame.value!!
        assertTrue("frames keep coming after the stream was switched off and on", later.seq != seq)
        assertTrue("the bed plays the mood too now", later.strips[0].map { it and 0xFFFFFF }.distinct().size > 5)

        assertTrue(repo.send("MOOD_BED 0"))
        assertTrue(repo.send("MOOD_OFF"))
        advanceTimeBy(500)
    }

    @Test
    fun fireKeepsToTheColoursOfTheMoodAndNeverRepeats() {
        val fire = MoodPreset(3, "Fire", listOf(0xFF1E00, 0xFF7800, 0xFFC83C), 70, 2000, MoodEffect.FIRE.wire, 60, 100)
        val a = MoodRender.frame(fire, 40, timeSec = 3.0, level = 1.0)
        val b = MoodRender.frame(fire, 40, timeSec = 13.0, level = 1.0)
        assertTrue(!a.contentEquals(b))
        for (c in a + b) assertTrue("fire is red or warmer", (c shr 16) and 0xFF >= c and 0xFF)
        // the embers are uneven: brighter and dimmer LEDs at the same moment
        val reds = a.map { (it shr 16) and 0xFF }
        assertTrue("uneven: $reds", reds.max() - reds.min() > 40)
    }

    @Test
    fun colourNamesReadLikeTheExample() {
        assertEquals("Orange → Pink → Purple", MoodPreset.colorNames(listOf(0xFF6B35, 0xFF3D81, 0x6C2BD9)))
    }

    @Test
    fun theSimulatedLightPlaysAMoodUntilADeskControlIsUsed() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        repo.setTransport(DemoTransport(backgroundScope, Random(1)))
        advanceTimeBy(1500)
        assertTrue(repo.send("MOOD_OFF")) // whatever an earlier test left playing
        advanceTimeBy(500)
        assertEquals(0, repo.lightState.value!!.moodId)

        for (cmd in sunset.commands()) assertTrue(repo.send(cmd))
        advanceTimeBy(500)
        assertEquals(sunset.wireId, repo.lightState.value!!.moodId)

        // the bed is its own light: its controls leave the mood alone
        assertTrue(repo.send("BED_BRIGHTNESS 30"))
        advanceTimeBy(500)
        assertEquals(sunset.wireId, repo.lightState.value!!.moodId)

        // a reconnect finds the mood still playing, so the desk tab can show it again
        repo.setTransport(DemoTransport(backgroundScope, Random(2)))
        advanceTimeBy(1500)
        assertEquals(sunset.wireId, repo.lightState.value!!.moodId)

        assertTrue(repo.send("DESK_BRIGHTNESS 50"))
        advanceTimeBy(500)
        assertEquals(0, repo.lightState.value!!.moodId)
    }
}
