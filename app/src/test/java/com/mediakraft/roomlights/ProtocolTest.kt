package com.mediakraft.roomlights

import com.mediakraft.roomlights.protocol.*
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {

    @Test
    fun testParseState() {
        val line = "STATE|BED=1,255,120,50,40,3000,23|DESK=1,0,120,255,60,7,20,70|VERSION=3"
        val msg = MessageParser.parse(line)
        assertTrue(msg is Msg.State)
        val state = (msg as Msg.State).state
        assertTrue(state.bed.on)
        assertEquals(255, state.bed.color.r)
        assertEquals(120, state.bed.color.g)
        assertEquals(50, state.bed.color.b)
        assertEquals(40, state.bed.brightness)
        assertEquals(3000, state.bed.fadeMs)
        assertEquals(23, state.bed.level)

        assertTrue(state.desk.on)
        assertEquals(0, state.desk.color.r)
        assertEquals(120, state.desk.color.g)
        assertEquals(255, state.desk.color.b)
        assertEquals(60, state.desk.brightness)
        assertEquals(7, state.desk.effectId)
        assertEquals(20, state.desk.speed)
        assertEquals(70, state.desk.intensity)
        assertEquals(3, state.version)
    }

    @Test
    fun testParseConfig() {
        val line = "CONFIG|LEN=40,40,60,55|REV=0,0,0,1|MAX=150"
        val msg = MessageParser.parse(line)
        assertTrue(msg is Msg.Config)
        val config = (msg as Msg.Config).config
        assertEquals(listOf(40, 40, 60, 55), config.len)
        assertEquals(listOf(false, false, false, true), config.rev)
        assertEquals(150, config.max)
    }

    @Test
    fun testParseInfo() {
        val line = "INFO|FW=3.0.0|PROTO=3|OTA=1|MAXSTRIP=150|CPRESETS=8"
        val msg = MessageParser.parse(line)
        assertTrue(msg is Msg.Info)
        val info = (msg as Msg.Info).info
        assertEquals("3.0.0", info.fw)
        assertEquals(3, info.proto)
        assertTrue(info.ota)
        assertEquals(150, info.maxStrip)
        assertEquals(8, info.cpresets)
    }

    @Test
    fun testParseStatus() {
        val line = "STATUS|UPTIME=86400|HEAP=182000|MINHEAP=176000|RESET=POWERON|SAVES=41|DROPPED=0|CONN=1"
        val msg = MessageParser.parse(line)
        assertTrue(msg is Msg.Status)
        val status = (msg as Msg.Status).status
        assertEquals(86400L, status.uptime)
        assertEquals(182000L, status.heap)
        assertEquals(176000L, status.minHeap)
        assertEquals("POWERON", status.reset)
        assertEquals(41, status.saves)
        assertEquals(0, status.dropped)
        assertEquals(1, status.conn)
    }

    @Test
    fun testParseCPreset() {
        val line = "CPRESET|1|my_chill|11|255|120|50|40|20|70"
        val msg = MessageParser.parse(line)
        assertTrue(msg is Msg.CPreset)
        val cp = (msg as Msg.CPreset).preset
        assertEquals(1, cp.slot)
        assertEquals("my_chill", cp.name)
        assertEquals(11, cp.effectId)
        assertEquals(255, cp.color.r)
        assertEquals(120, cp.color.g)
        assertEquals(50, cp.color.b)
        assertEquals(40, cp.brightness)
        assertEquals(20, cp.speed)
        assertEquals(70, cp.intensity)
    }

    @Test
    fun testParseAckAndPong() {
        assertEquals(Msg.Ack("BED_ON"), MessageParser.parse("ACK|BED_ON"))
        assertEquals(Msg.Pong, MessageParser.parse("PONG"))
    }

    @Test
    fun configOfFirmware30HasFourFixedStrips() {
        val config = (MessageParser.parse("CONFIG|LEN=40,40,60,55|REV=0,0,0,1|MAX=150") as Msg.Config).config
        assertEquals(listOf(25, 26, 27, 32), config.strips.map { it.pin })
        assertEquals(listOf(Zone.BED, Zone.BED, Zone.DESK, Zone.DESK), config.strips.map { it.zone })
        assertEquals(listOf("BED 1", "BED 2", "DESK 1", "DESK 2"), (1..4).map { config.label(it) })
        assertFalse(config.hasFreeSlot)
    }

    @Test
    fun configOfFirmware31HasPinsZonesAndColours() {
        val line = "CONFIG|LEN=40,0,60,55,20,0,0,0|REV=0,0,0,1,0,0,0,0|MAX=150" +
            "|PIN=25,0,27,32,33,0,0,0|ZONE=B,-,D,D,B,-,-,-|COL=-,-,FF0050,-,-,-,-,-"
        val config = (MessageParser.parse(line) as Msg.Config).config
        assertEquals(8, config.slots)
        assertEquals(listOf(1, 3, 4, 5), config.strips.map { it.number })
        assertEquals(listOf(1, 5), config.inZone(Zone.BED).map { it.number })
        assertEquals("BED 2", config.label(5))
        assertEquals("DESK 1", config.label(3))
        assertEquals(Rgb(255, 0, 80), config.strips.first { it.number == 3 }.color)
        assertNull(config.strips.first { it.number == 4 }.color)
        assertTrue(config.strips.first { it.number == 4 }.reversed)
        assertTrue(config.hasFreeSlot)
        assertFalse(25 in config.freePins)
        assertTrue(26 in config.freePins)
        assertEquals("STRIP_ADD 26 30 DESK", Cmd.stripAdd(26, 30, Zone.DESK))
    }

    @Test
    fun testParseErrorAndOta() {
        val err = MessageParser.parse("ERROR|BAD_ARGS|BED_COLOR 1")
        assertTrue(err is Msg.Error)
        assertEquals("BAD_ARGS", (err as Msg.Error).code)
        assertEquals("BED_COLOR 1", err.command)

        val ota = MessageParser.parse("OTA|READY|1024")
        assertTrue(ota is Msg.Ota)
        assertEquals("READY", (ota as Msg.Ota).type)
        assertEquals("1024", ota.detail)
    }

    @Test
    fun testCmdBuilders() {
        assertEquals("BED_ON", Cmd.bedOn())
        assertEquals("BED_COLOR 255 170 90", Cmd.bedColor(255, 170, 90))
        assertEquals("DESK_EFFECT chill", Cmd.deskEffect("Chill"))
        assertEquals("PRESET ocean", Cmd.preset("Ocean"))
    }
}
