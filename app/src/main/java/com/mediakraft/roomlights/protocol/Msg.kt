package com.mediakraft.roomlights.protocol

data class Rgb(val r: Int, val g: Int, val b: Int) {
    override fun toString() = "$r,$g,$b"
}

data class BedState(
    val on: Boolean,
    val color: Rgb,
    val brightness: Int,
    val fadeMs: Int,
    val level: Int
)

data class DeskState(
    val on: Boolean,
    val color: Rgb,
    val brightness: Int,
    val effectId: Int,
    val speed: Int,
    val intensity: Int
)

data class LightState(
    val bed: BedState,
    val desk: DeskState,
    val version: Int,
    /** Id of the mood that is playing on the desk, 0 = none (firmware 3.3+). */
    val moodId: Int = 0,
    /** True when the bed strips play the mood too instead of being the bed light (firmware 3.5+). */
    val moodBed: Boolean = false,
    /** "off", "screen" or "music": a PC or phone is streaming to the light (firmware 5.0+). */
    val live: String = "off",
    /** LIVE_BRI: the phone's share (0-100 %) of the brightness the PC / music sends. */
    val liveBri: Int = 100
)

/**
 * Screen sync settings (firmware 5.0+). The light keeps them and passes them to the PC app.
 * [mode]: smart (one colour for the room) or edges (each strip copies a screen edge).
 * [area]: full, center, top, bottom, left, right. [lock]: share (%) from which the colour is pure. [speed]: 0-100.
 */
data class SyncSettings(
    val mode: String = "smart",
    val area: String = "full",
    val lock: Int = 60,
    val speed: Int = 50
)

/** The light's home Wi-Fi (firmware 5.0+). [ssid] is plain text, [ip] empty while not connected. */
data class WifiInfo(
    val state: String,
    val ssid: String,
    val ip: String,
    val rssi: Int,
    val host: String
) {
    val connected: Boolean get() = state == "CONNECTED"
}

enum class Zone { BED, DESK }

/** One strip that exists on the light. [number] is its slot, the strip number of the protocol (1-based). */
data class StripInfo(
    val number: Int,
    val pin: Int,
    val leds: Int,
    val zone: Zone,
    val reversed: Boolean,
    /** The strip's own colour, or null when it shows the colour of its zone. */
    val color: Rgb? = null,
    /** The desk strip's own effect, or null when it runs the effect of the whole desk. */
    val fx: StripFx? = null,
    /** The strip's own brightness, as a percentage of the brightness of its zone (firmware 3.4+). */
    val brightness: Int = 100
)

/** An effect that one desk strip runs by itself (firmware 3.2+). */
data class StripFx(val effectId: Int, val speed: Int, val intensity: Int)

/**
 * One entry per strip slot. Firmware 3.0 has four fixed strips and reports only [len] and [rev];
 * firmware 3.1 has eight slots and also reports the data [pin] (0 = empty slot) and the [zone].
 */
data class StripConfig(
    val len: List<Int>,
    val rev: List<Boolean>,
    val max: Int,
    val pin: List<Int> = LEGACY_PINS.take(len.size),
    val zone: List<Zone?> = LEGACY_ZONES.take(len.size),
    /** Own colour per slot; null = the strip follows the BED / DESK colour. */
    val color: List<Rgb?> = emptyList(),
    /** Own effect per slot; null = the strip runs the desk effect. */
    val fx: List<StripFx?> = emptyList(),
    /** Own brightness per slot, % of the zone's brightness; empty before firmware 3.4 (all 100). */
    val bright: List<Int> = emptyList()
) {
    companion object {
        val LEGACY_PINS = listOf(25, 26, 27, 32)
        val LEGACY_ZONES = listOf(Zone.BED, Zone.BED, Zone.DESK, Zone.DESK)

        /** Data pins the firmware accepts for a strip on the ESP32 DevKit. */
        val ALLOWED_PINS = listOf(4, 13, 14, 16, 17, 18, 19, 21, 22, 23, 25, 26, 27, 32, 33)
    }

    /** The strips that exist, in slot order. */
    val strips: List<StripInfo> = len.indices.mapNotNull { i ->
        val p = pin.getOrElse(i) { 0 }
        val z = zone.getOrNull(i)
        if (p == 0 || z == null) null
        else StripInfo(i + 1, p, len[i], z, rev.getOrElse(i) { false }, color.getOrNull(i), fx.getOrNull(i), bright.getOrElse(i) { 100 })
    }

    val slots: Int get() = len.size
    val hasFreeSlot: Boolean get() = strips.size < slots
    val freePins: List<Int> get() = ALLOWED_PINS - strips.map { it.pin }.toSet()

    fun inZone(zone: Zone): List<StripInfo> = strips.filter { it.zone == zone }

    /** "BED 2", "DESK 1": the zone and the strip's place among the strips of that zone. */
    fun label(number: Int): String {
        val strip = strips.firstOrNull { it.number == number } ?: return "Strip $number"
        return "${strip.zone.name} ${inZone(strip.zone).indexOf(strip) + 1}"
    }
}

data class DeviceInfo(
    val fw: String,
    val proto: Int,
    val ota: Boolean,
    val maxStrip: Int,
    val cpresets: Int
) {
    /** Adding, removing, moving and colouring single strips came with protocol 4 (firmware 3.1.0). */
    val canEditStrips: Boolean get() = proto >= 4

    /** Moving a strip to another data pin (STRIP_PIN) came with protocol 5 (firmware 3.1.1). */
    val canEditPins: Boolean get() = proto >= 5

    /** An own effect per desk strip (STRIP_FX) came with protocol 6 (firmware 3.2.0). */
    val canStripFx: Boolean get() = proto >= 6

    /** The mood light (MOOD_COLORS / MOOD_PLAY) came with protocol 7 (firmware 3.3.0). */
    val canMood: Boolean get() = proto >= 7

    /** An own brightness per strip (STRIP_BRIGHT) came with protocol 8 (firmware 3.4.0). */
    val canStripBright: Boolean get() = proto >= 8

    /** Since protocol 9 (firmware 3.5.0) a mood is for the desk, and MOOD_BED lets the bed follow it. */
    val canMoodBed: Boolean get() = proto >= 9

    /**
     * Protocol 10 is the final firmware (4.0.0): the running-lights mood and the new fire, and
     * no desk effects or presets on the light any more. The app is made for this one.
     */
    val isFinal: Boolean get() = proto >= 10

    /** Wi-Fi with Bluetooth as the backup, and screen / music sync, came with protocol 11 (firmware 5.0.0). */
    val canWifi: Boolean get() = proto >= 11
}

data class DeviceStatus(
    val uptime: Long,
    val heap: Long,
    val minHeap: Long,
    val reset: String,
    val saves: Int,
    val dropped: Int,
    val conn: Int
)

data class CustomPreset(
    val slot: Int,
    val name: String,
    val effectId: Int,
    val color: Rgb,
    val brightness: Int,
    val speed: Int,
    val intensity: Int
)

data class LedFrame(
    val seq: Int,
    val strips: List<IntArray>
)

sealed class Msg {
    data class State(val state: LightState) : Msg()
    data class Wifi(val wifi: WifiInfo) : Msg()
    data class Sync(val sync: SyncSettings) : Msg()
    data class Config(val config: StripConfig) : Msg()
    data class Info(val info: DeviceInfo) : Msg()
    data class Status(val status: DeviceStatus) : Msg()
    data class Frame(val frame: LedFrame) : Msg()
    data class CPreset(val preset: CustomPreset) : Msg()
    data class CPresetEmpty(val slot: Int) : Msg()
    object CPresetEnd : Msg()
    data class Effects(val effects: Map<Int, String>) : Msg()
    data class Presets(val presets: List<String>) : Msg()
    data class Help(val text: String) : Msg()
    object HelpEnd : Msg()
    data class Ack(val command: String) : Msg()
    object Pong : Msg()
    data class Error(val code: String, val command: String) : Msg()
    data class Ota(val type: String, val detail: String) : Msg()

    /**
     * What the mood that is playing looks like (firmware 4.1.0): sent when another phone
     * started or changed it. [id] is [com.mediakraft.roomlights.data.MoodPreset.wireId].
     */
    data class MoodSet(
        val id: Int,
        val effect: String,
        val brightness: Int,
        val speed: Int,
        val saturation: Int,
        val colors: List<Int>
    ) : Msg()
    data class Unknown(val line: String) : Msg()
    data class Malformed(val line: String) : Msg()
}
