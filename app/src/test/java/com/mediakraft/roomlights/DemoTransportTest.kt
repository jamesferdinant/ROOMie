package com.mediakraft.roomlights

import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.DemoTransport
import com.mediakraft.roomlights.data.FirmwareUpdate
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.MessageParser
import com.mediakraft.roomlights.protocol.Msg
import com.mediakraft.roomlights.protocol.Rgb
import com.mediakraft.roomlights.protocol.Zone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class DemoTransportTest {

    /** Starts a demo transport and records everything it says. */
    private suspend fun TestScope.startDemo(): Pair<DemoTransport, MutableList<String>> {
        val demo = DemoTransport(backgroundScope, Random(1))
        val received = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { demo.lines.collect { received += it } }
        demo.connect()
        runCurrent()
        return demo to received
    }

    @Test
    fun connectGoesToDemoState() = runTest {
        val demo = DemoTransport(backgroundScope)
        assertEquals(ConnState.Disconnected, demo.state.value)
        demo.connect()
        assertEquals(ConnState.Demo, demo.state.value)
    }

    @Test
    fun bedOnIsAckedAndReportedWithin500ms() = runTest {
        val (demo, received) = startDemo()
        demo.sendLine("BED_OFF")
        advanceTimeBy(100)
        received.clear()

        demo.sendLine("BED_ON")
        advanceTimeBy(500)
        assertTrue("ACK|BED_ON" in received)
        val state = received.map { MessageParser.parse(it) }.filterIsInstance<Msg.State>().first()
        assertTrue(state.state.bed.on)
    }

    @Test
    fun repliesTake30To80ms() = runTest {
        val (demo, received) = startDemo()
        demo.sendLine("PING")
        advanceTimeBy(29)
        assertFalse("PONG" in received)
        advanceTimeBy(52)
        assertTrue("PONG" in received)
    }

    @Test
    fun streamOnSendsFramesOfTheConfiguredLength() = runTest {
        val (demo, received) = startDemo()
        demo.sendLine("GET_CONFIG")
        demo.sendLine("STREAM ON 12")
        advanceTimeBy(1200)

        val config = received.map { MessageParser.parse(it) }.filterIsInstance<Msg.Config>().single().config
        val frames = received.filter { it.startsWith("FRAME|") }
        assertTrue("expected at least 5 frames, got ${frames.size}", frames.size >= 5)
        for (frame in frames) {
            val bytes = Base64.getDecoder().decode(frame.split("|")[2])
            assertEquals(config.len.sum() * 3, bytes.size)
        }
        assertTrue(MessageParser.parse(frames.first(), config.len) is Msg.Frame)

        received.clear()
        demo.sendLine("STREAM OFF")
        advanceTimeBy(100)
        received.clear()
        advanceTimeBy(1000)
        assertTrue(received.none { it.startsWith("FRAME|") })
    }

    @Test
    fun badInputIsRejected() = runTest {
        val (demo, received) = startDemo()
        demo.sendLine("BED_COLOR 1")
        demo.sendLine("BED_COLOR 1 2 999")
        demo.sendLine("DESK_EFFECT rainbow")
        demo.sendLine("NOT_A_COMMAND")
        advanceTimeBy(500)
        assertTrue("ERROR|BAD_ARGS|BED_COLOR 1" in received)
        assertTrue("ERROR|BAD_ARGS|BED_COLOR 1 2 999" in received)
        // the final firmware has no desk effects: everything animated is a mood
        assertTrue("ERROR|UNKNOWN_CMD|DESK_EFFECT rainbow" in received)
        assertTrue("ERROR|UNKNOWN_CMD|NOT_A_COMMAND" in received)
    }

    @Test
    fun everyCommandGetsAnAnswer() = runTest {
        val (demo, received) = startDemo()
        val expected = linkedMapOf(
            "PING" to "PONG",
            "GET_INFO" to "INFO|",
            "GET_CONFIG" to "CONFIG|",
            "GET_STATE" to "STATE|",
            "STATUS" to "STATUS|",
            "HELP" to "HELP_END",
            "ALL_OFF" to "ACK|ALL_OFF",
            "BED_OFF" to "ACK|BED_OFF",
            "BED_COLOR 255 0 0" to "ACK|BED_COLOR 255 0 0",
            "BED_BRIGHTNESS 80" to "ACK|BED_BRIGHTNESS 80",
            "BED_FADE 1000" to "ACK|BED_FADE 1000",
            "DESK_ON" to "ACK|DESK_ON",
            "DESK_OFF" to "ACK|DESK_OFF",
            "DESK_COLOR 1 2 3" to "ACK|DESK_COLOR 1 2 3",
            "DESK_BRIGHTNESS 10" to "ACK|DESK_BRIGHTNESS 10",
            "STRIP_LEN 3 30" to "ACK|STRIP_LEN 3 30",
            "STRIP_REVERSE 1 1" to "ACK|STRIP_REVERSE 1 1",
            "STRIP_BRIGHT 2 50" to "ACK|STRIP_BRIGHT 2 50",
            "TEST_STRIP 3" to "ACK|TEST_STRIP 3",
            "STRIP_ADD 33 20 DESK" to "ACK|STRIP_ADD 33 20 DESK",
            "STRIP_ZONE 5 BED" to "ACK|STRIP_ZONE 5 BED",
            "STRIP_COLOR 5 255 0 80" to "ACK|STRIP_COLOR 5 255 0 80",
            "STRIP_COLOR 5 OFF" to "ACK|STRIP_COLOR 5 OFF",
            "STRIP_DEL 5" to "ACK|STRIP_DEL 5",
            "STREAM ON 12" to "ACK|STREAM ON 12",
            "STREAM OFF" to "ACK|STREAM OFF",
            "MOOD_PLAY 7 fade 60 2000 50 100" to "ERROR|NO_COLORS|", // the colours come first
            "MOOD_COLORS FF6B35 FF3D81 6C2BD9" to "ACK|MOOD_COLORS FF6B35 FF3D81 6C2BD9",
            "MOOD_PLAY 7 gradient 60 2000 50 100" to "ACK|MOOD_PLAY 7 gradient 60 2000 50 100",
            "MOOD_PLAY 7 sparkle 60 2000 50 100" to "ERROR|UNKNOWN_EFFECT|",
            "MOOD_BED 1" to "ACK|MOOD_BED 1",
            "MOOD_OFF" to "ACK|MOOD_OFF",
            "FACTORY_RESET" to "ACK|FACTORY_RESET"
        )
        for ((cmd, answer) in expected) {
            received.clear()
            demo.sendLine(cmd)
            advanceTimeBy(90)
            assertTrue("$cmd should be answered with $answer but got $received", received.any { it.startsWith(answer) })
        }
    }

    @Test
    fun stateAndConfigFollowTheCommands() = runTest {
        val (demo, received) = startDemo()
        demo.sendLine("DESK_BRIGHTNESS 33")
        demo.sendLine("STRIP_LEN 3 30")
        advanceTimeBy(500)
        val msgs = received.map { MessageParser.parse(it) }
        assertEquals(33, msgs.filterIsInstance<Msg.State>().last().state.desk.brightness)
        assertEquals(listOf(40, 40, 30, 55, 0, 0, 0, 0), msgs.filterIsInstance<Msg.Config>().last().config.len)
    }

    @Test
    fun demoLinesReachTheRepository() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        repo.setTransport(DemoTransport(backgroundScope, Random(1)))
        advanceTimeBy(1500)

        assertEquals(ConnState.Demo, repo.connState.value)
        assertNotNull(repo.deviceInfo.value)
        assertEquals(11, repo.deviceInfo.value!!.proto)
        assertEquals(listOf(40, 40, 60, 55, 0, 0, 0, 0), repo.stripConfig.value.len)
        assertTrue(repo.lightState.value!!.bed.on)
        val frame = repo.currentFrame.value
        assertNotNull("FRAMEs should arrive after the connect sequence", frame)
        assertEquals(listOf(40, 40, 60, 55, 0, 0, 0, 0), frame!!.strips.map { it.size })

        assertTrue(repo.send("BED_OFF"))
        advanceTimeBy(500)
        assertFalse(repo.lightState.value!!.bed.on)
    }

    @Test
    fun addedStripShowsUpInItsZoneWithItsPinAndColour() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        repo.setTransport(DemoTransport(backgroundScope, Random(1)))
        advanceTimeBy(1500)
        assertEquals(listOf("BED 1", "BED 2"), repo.stripConfig.value.inZone(Zone.BED).map { repo.stripConfig.value.label(it.number) })

        assertTrue(repo.send(Cmd.stripAdd(33, 20, Zone.DESK)))
        assertTrue(repo.send(Cmd.stripAdd(13, 12, Zone.BED)))
        advanceTimeBy(500)
        val config = repo.stripConfig.value
        assertEquals(listOf(3, 4, 5), config.inZone(Zone.DESK).map { it.number })
        assertEquals(listOf(1, 2, 6), config.inZone(Zone.BED).map { it.number })
        assertEquals("DESK 3", config.label(5))
        assertEquals(33, config.strips.first { it.number == 5 }.pin)
        assertEquals(20, config.strips.first { it.number == 5 }.leds)
        assertFalse(33 in config.freePins)

        // a pin can only carry one strip, and only real output pins are accepted
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repo.messages.collect { messages += it } }
        repo.send(Cmd.stripAdd(33, 5, Zone.BED))
        repo.send("STRIP_ADD 34 5 BED")
        advanceTimeBy(500)
        assertTrue(messages.any { "PIN_IN_USE" in it })
        assertTrue(messages.any { "BAD_PIN" in it })

        // own colour, then back to the zone colour
        repo.send(Cmd.stripColor(5, 255, 0, 80))
        advanceTimeBy(500)
        assertEquals(Rgb(255, 0, 80), repo.stripConfig.value.strips.first { it.number == 5 }.color)
        // the strip shows its own colour at the desk brightness (60 %), not the desk effect
        assertEquals(0xFF990030.toInt(), repo.currentFrame.value!!.strips[4].first())
        repo.send(Cmd.stripColorOff(5))
        advanceTimeBy(500)
        assertNull(repo.stripConfig.value.strips.first { it.number == 5 }.color)

        // moving it to the bed and removing it
        repo.send(Cmd.stripZone(5, Zone.BED))
        advanceTimeBy(500)
        assertEquals(listOf(1, 2, 5, 6), repo.stripConfig.value.inZone(Zone.BED).map { it.number })
        repo.send(Cmd.stripDel(5))
        advanceTimeBy(500)
        assertEquals(listOf(1, 2, 3, 4, 6), repo.stripConfig.value.strips.map { it.number })

        // rewiring: a free pin is simply taken, a used pin is swapped with the strip that had it
        advanceTimeBy(4000)
        repo.send(Cmd.stripPin(1, 33))
        advanceTimeBy(4000)
        assertEquals(33, repo.stripConfig.value.strips.first { it.number == 1 }.pin)
        repo.send(Cmd.stripPin(1, 27))
        advanceTimeBy(4000)
        assertEquals(27, repo.stripConfig.value.strips.first { it.number == 1 }.pin)
        assertEquals(33, repo.stripConfig.value.strips.first { it.number == 3 }.pin)
        assertEquals(Zone.DESK, repo.stripConfig.value.strips.first { it.number == 3 }.zone)
    }

    @Test
    fun firmwareUpdateRunsToTheEndInDemoMode() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        repo.setTransport(DemoTransport(backgroundScope, Random(1)))
        advanceTimeBy(1500)

        assertTrue(repo.startFirmwareUpdate(ByteArray(70_000)))
        advanceTimeBy(500)
        assertEquals(ConnState.Updating, repo.connState.value)
        assertTrue(repo.firmwareUpdate.value is FirmwareUpdate.Running)

        advanceTimeBy(10_000)
        assertEquals(FirmwareUpdate.Done, repo.firmwareUpdate.value)
        assertEquals(ConnState.Demo, repo.connState.value)
        assertTrue(repo.send("BED_OFF"))
    }
}
