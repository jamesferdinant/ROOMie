package com.mediakraft.roomlights.bluetooth

import com.mediakraft.roomlights.data.MoodEffect
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.data.MoodRender
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin
import kotlin.random.Random

/**
 * Simulated light controller. Answers every command the way the ESP32 does
 * (ACK / ERROR plus STATE, CONFIG, …) with 30-80 ms latency and renders FRAMEs while STREAM is on.
 */
class DemoTransport(
    parentScope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val random: Random = Random.Default
) : Transport {
    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected)
    override val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 256)
    override val lines: Flow<String> = _lines.asSharedFlow()

    private val _info = MutableStateFlow(TransportInfo(kind = "Demo", deviceName = "Simulated light"))
    override val info: StateFlow<TransportInfo> = _info.asStateFlow()

    override var logger: ((String) -> Unit)? = null

    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private val inbox = Channel<String>(Channel.UNLIMITED)
    private val mutex = Mutex()
    private var streamJob: Job? = null
    private var started = false

    // ---- simulated device state ----
    private var bedOn = true
    private var bedColor = intArrayOf(255, 120, 50)
    private var bedBright = 40
    private var bedFadeMs = 3000
    private var bedLevel = 40

    private var deskOn = true
    private var deskColor = intArrayOf(0, 120, 255)
    private var deskBright = 60
    private var deskEffectId = 0 // the desk is a plain light; everything animated is a mood
    private var deskSpeed = 20
    private var deskIntensity = 70

    // eight strip slots like firmware 3.1; pin 0 = empty slot
    private var stripPins = intArrayOf(25, 26, 27, 32, 0, 0, 0, 0)
    private var stripLens = intArrayOf(40, 40, 60, 55, 0, 0, 0, 0)
    private var stripDesk = booleanArrayOf(false, false, true, true, false, false, false, false)
    private var stripRev = booleanArrayOf(false, false, false, true, false, false, false, false)
    private var stripColors = arrayOfNulls<IntArray>(SLOTS)
    /** Own effect per slot as (effect id, speed, intensity), like firmware 3.2. */
    private var stripFx = arrayOfNulls<IntArray>(SLOTS)
    /** Own brightness per slot, % of the zone's brightness, like firmware 3.4. */
    private var stripBright = IntArray(SLOTS) { 100 }
    private val maxStrip = 150

    private val cpresets = sortedMapOf(1 to "my_chill|11|255|120|50|40|20|70")

    // mood light like firmware 3.3: MOOD_COLORS hands over the colours, MOOD_PLAY starts the mood
    private var moodColors = listOf<Int>()
    // Both are remembered across reconnects (the real light keeps them in its EEPROM).
    private var mood: MoodPreset? = lastMood
        set(value) {
            field = value
            lastMood = value
        }
    /** Like firmware 3.5: the mood is for the desk, and the bed plays it too only while this is on. */
    private var moodBed = lastMoodBed
        set(value) {
            field = value
            lastMoodBed = value
        }
    private var moodClock = 0.0

    private var seq = 0
    private var phase = 0.0
    private var streamFps = 12
    private var uptimeTicks = 0L
    private var saves = 12
    private var testStrip = -1
    private var testFramesLeft = 0
    private var testFramesTotal = 1
    private var otaTotal = 0
    private var otaReceived = 0

    override suspend fun connect() {
        if (started) return
        started = true
        logger?.invoke("demo transport started (simulated light, no Bluetooth)")
        _state.value = ConnState.Demo
        scope.launch {
            for (line in inbox) {
                delay(random.nextLong(30, 81))
                mutex.withLock { handle(line.trim()) }
            }
        }
        scope.launch {
            while (isActive) {
                delay(FADE_TICK_MS)
                mutex.withLock { tickFade() }
            }
        }
    }

    override suspend fun sendLine(line: String) {
        inbox.send(line)
    }

    /** Firmware image data after OTA_BEGIN: confirmed per block like the ESP32, then OTA|OK. */
    override suspend fun sendBytes(bytes: ByteArray) {
        mutex.withLock {
            if (otaTotal == 0) return
            val before = otaReceived
            otaReceived = minOf(otaReceived + bytes.size, otaTotal)
            val done = otaReceived == otaTotal
            if (done) {
                otaTotal = 0
                _lines.emit("OTA|PROG|$otaReceived")
                _lines.emit("OTA|OK|REBOOTING")
            } else if (otaReceived / OTA_BLOCK != before / OTA_BLOCK) {
                _lines.emit("OTA|PROG|${otaReceived / OTA_BLOCK * OTA_BLOCK}")
            }
        }
    }

    override fun close() {
        job.cancel()
        inbox.close()
        _state.value = ConnState.Disconnected
    }

    // ---- command handling ----

    private suspend fun handle(cmd: String) {
        if (cmd.isEmpty()) return
        val parts = cmd.split(Regex("\\s+"))
        val name = parts[0].uppercase()
        val args = parts.drop(1)

        suspend fun ack() = _lines.emit("ACK|$cmd")
        suspend fun badArgs() = _lines.emit("ERROR|BAD_ARGS|$cmd")
        fun ints(count: Int, range: IntRange): List<Int>? {
            if (args.size != count) return null
            val values = args.map { it.toIntOrNull() ?: return null }
            return if (values.all { it in range }) values else null
        }

        // the final firmware (4.0) has no desk effects, built-in or custom presets any more
        if (name in REMOVED) return _lines.emit("ERROR|UNKNOWN_CMD|$cmd")

        // a desk control takes the desk back from the mood (the bed controls never end it)
        val deskStripColor = name == "STRIP_COLOR" && existingStrip(args.take(1), 1)?.let { stripDesk[it] } == true
        if (name.startsWith("DESK_") || name in MOOD_ENDERS || deskStripColor) mood = null

        when (name) {
            "MOOD_BED" -> {
                val v = ints(1, 0..1) ?: return badArgs()
                moodBed = v[0] == 1; saves++; ack(); emitState()
            }
            "MOOD_COLORS" -> {
                val colors = args.map { it.takeIf { hex -> hex.length == 6 }?.toIntOrNull(16) ?: return badArgs() }
                if (colors.isEmpty() || colors.size > 6) return badArgs()
                moodColors = colors; ack()
            }
            "MOOD_PLAY" -> {
                if (args.size != 6) return badArgs()
                val id = args[0].toIntOrNull()?.takeIf { it in 1..65535 } ?: return badArgs()
                val effect = MoodEffect.entries.firstOrNull { it.wire == args[1].lowercase() }
                    ?: return _lines.emit("ERROR|UNKNOWN_EFFECT|$cmd")
                val v = args.drop(2).map { it.toIntOrNull() ?: return badArgs() }
                if (moodColors.isEmpty()) return _lines.emit("ERROR|NO_COLORS|$cmd")
                mood = MoodPreset(
                    id = id - 1L, name = "", colors = moodColors, brightness = v[0].coerceIn(0, 100),
                    transitionMs = v[1].coerceIn(0, 60000), effect = effect.wire,
                    speed = v[2].coerceIn(0, 100), saturation = v[3].coerceIn(0, 100)
                )
                saves++; ack(); emitState()
            }
            "MOOD_OFF" -> { mood = null; ack(); emitState() }

            "PING" -> _lines.emit("PONG")
            "GET_STATE" -> emitState()
            "GET_CONFIG" -> emitConfig()
            "GET_INFO" -> _lines.emit("INFO|FW=5.1.0-demo|PROTO=11|OTA=1|MAXSTRIP=$maxStrip|CPRESETS=8|SLOTS=$SLOTS")
            "STATUS" -> _lines.emit(
                "STATUS|UPTIME=${3600 + uptimeTicks * FADE_TICK_MS / 1000}|HEAP=182000|MINHEAP=176000" +
                    "|RESET=POWERON|SAVES=$saves|DROPPED=0|CONN=1"
            )
            "LIST_EFFECTS" -> _lines.emit(
                "EFFECTS|" + EFFECTS.entries.joinToString(",") { "${it.value}=${it.key}" }
            )
            "LIST_PRESETS" -> _lines.emit("PRESETS|" + PRESETS.keys.joinToString(","))
            "HELP" -> {
                val wanted = args.firstOrNull()?.uppercase()
                for ((section, entries) in HELP) {
                    val shown = entries.filter { wanted == null || it.first.startsWith(wanted) }
                    if (shown.isEmpty()) continue
                    if (wanted == null) _lines.emit("HELP|--- $section ---")
                    for ((usage, text) in shown) _lines.emit("HELP|$usage|$text")
                }
                _lines.emit("HELP_END")
            }
            "ALL_OFF" -> { bedOn = false; deskOn = false; ack(); emitState() }
            "FACTORY_RESET" -> { factoryReset(); ack(); emitConfig(); emitState() }

            "BED_ON" -> { bedOn = true; ack(); emitState() }
            "BED_OFF" -> { bedOn = false; ack(); emitState() }
            "BED_COLOR" -> {
                val v = ints(3, 0..255) ?: return badArgs()
                bedColor = v.toIntArray(); ack(); emitState()
            }
            "BED_BRIGHTNESS" -> {
                val v = ints(1, 0..100) ?: return badArgs()
                bedBright = v[0]; ack(); emitState()
            }
            "BED_FADE" -> {
                val v = ints(1, 0..60000) ?: return badArgs()
                bedFadeMs = v[0]; ack(); emitState()
            }

            "DESK_ON" -> { deskOn = true; ack(); emitState() }
            "DESK_OFF" -> { deskOn = false; ack(); emitState() }
            "DESK_COLOR" -> {
                val v = ints(3, 0..255) ?: return badArgs()
                deskColor = v.toIntArray(); deskEffectId = 0; ack(); emitState()
            }
            "DESK_BRIGHTNESS" -> {
                val v = ints(1, 0..100) ?: return badArgs()
                deskBright = v[0]; ack(); emitState()
            }
            "DESK_SPEED" -> {
                val v = ints(1, 0..100) ?: return badArgs()
                deskSpeed = v[0]; ack(); emitState()
            }
            "DESK_INTENSITY" -> {
                val v = ints(1, 0..100) ?: return badArgs()
                deskIntensity = v[0]; ack(); emitState()
            }
            "DESK_EFFECT" -> {
                val id = EFFECTS[args.singleOrNull()?.lowercase()] ?: return badArgs()
                deskEffectId = id; deskOn = true; ack(); emitState()
            }
            "PRESET" -> {
                val preset = PRESETS[args.singleOrNull()?.lowercase()] ?: return badArgs()
                deskEffectId = preset.effectId
                preset.color?.let { deskColor = it.copyOf() }
                preset.brightness?.let { deskBright = it }
                deskOn = true
                ack(); emitState()
            }

            "STRIP_ADD" -> {
                if (args.size != 3) return badArgs()
                val pin = args[0].toIntOrNull() ?: return badArgs()
                val len = args[1].toIntOrNull()?.takeIf { it in 0..maxStrip } ?: return badArgs()
                val zone = args[2].uppercase().takeIf { it == "BED" || it == "DESK" } ?: return badArgs()
                if (pin !in ALLOWED_PINS) return _lines.emit("ERROR|BAD_PIN|$cmd")
                if (pin in stripPins) return _lines.emit("ERROR|PIN_IN_USE|$cmd")
                val slot = stripPins.indexOf(0).takeIf { it >= 0 } ?: return _lines.emit("ERROR|NO_FREE_SLOT|$cmd")
                stripPins[slot] = pin; stripLens[slot] = len; stripDesk[slot] = zone == "DESK"
                stripRev[slot] = false; stripColors[slot] = null; stripFx[slot] = null
                saves++; ack(); emitConfig()
            }
            "STRIP_DEL" -> {
                val slot = existingStrip(args, 1) ?: return noStrip(cmd)
                stripPins[slot] = 0; stripLens[slot] = 0; stripDesk[slot] = false
                stripRev[slot] = false; stripColors[slot] = null; stripFx[slot] = null
                saves++; ack(); emitConfig()
            }
            "STRIP_PIN" -> {
                val slot = existingStrip(args, 2) ?: return noStrip(cmd)
                val pin = args[1].toIntOrNull() ?: return badArgs()
                if (pin !in ALLOWED_PINS) return _lines.emit("ERROR|BAD_PIN|$cmd")
                val other = stripPins.indexOf(pin)
                if (other >= 0 && other != slot) stripPins[other] = stripPins[slot] // the two strips swap pins
                stripPins[slot] = pin
                saves++; ack(); emitConfig()
            }
            "STRIP_ZONE" -> {
                val slot = existingStrip(args, 2) ?: return noStrip(cmd)
                val zone = args[1].uppercase().takeIf { it == "BED" || it == "DESK" } ?: return badArgs()
                stripDesk[slot] = zone == "DESK"; saves++; ack(); emitConfig()
            }
            "STRIP_COLOR" -> {
                if (args.size == 2 && args[1].uppercase() == "OFF") {
                    val slot = existingStrip(args, 2) ?: return noStrip(cmd)
                    stripColors[slot] = null
                } else {
                    val slot = existingStrip(args, 4) ?: return noStrip(cmd)
                    val rgb = args.drop(1).map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return badArgs() }
                    stripColors[slot] = rgb.toIntArray()
                }
                saves++; ack(); emitConfig()
            }
            "STRIP_FX" -> {
                if (args.size != 2 && args.size != 4) return badArgs()
                val slot = existingStrip(args.take(1), 1) ?: return noStrip(cmd)
                if (!stripDesk[slot]) return _lines.emit("ERROR|NOT_DESK|$cmd")
                if (args[1].uppercase() == "OFF") {
                    stripFx[slot] = null
                } else {
                    val id = EFFECTS[args[1].lowercase()] ?: return _lines.emit("ERROR|UNKNOWN_EFFECT|$cmd")
                    val old = stripFx[slot]
                    val speed = args.getOrNull(2)?.let { it.toIntOrNull()?.takeIf { v -> v in 0..100 } ?: return badArgs() }
                    val intensity = args.getOrNull(3)?.let { it.toIntOrNull()?.takeIf { v -> v in 0..100 } ?: return badArgs() }
                    stripFx[slot] = intArrayOf(id, speed ?: old?.get(1) ?: 40, intensity ?: old?.get(2) ?: 60)
                }
                saves++; ack(); emitConfig()
            }
            "STRIP_BRIGHT" -> {
                val slot = existingStrip(args, 2) ?: return noStrip(cmd)
                val percent = args[1].toIntOrNull() ?: return badArgs()
                stripBright[slot] = percent.coerceIn(0, 100); saves++; ack(); emitConfig()
            }
            "STRIP_LEN" -> {
                val slot = existingStrip(args, 2) ?: return noStrip(cmd)
                val len = args[1].toIntOrNull()?.takeIf { it in 0..maxStrip } ?: return badArgs()
                stripLens[slot] = len; saves++; ack(); emitConfig()
            }
            "STRIP_LENS" -> {
                val v = ints(4, 0..maxStrip) ?: return badArgs()
                for (i in 0 until 4) if (stripPins[i] != 0) stripLens[i] = v[i]
                saves++; ack(); emitConfig()
            }
            "STRIP_REVERSE" -> {
                val slot = existingStrip(args, 2) ?: return noStrip(cmd)
                val rev = args[1].toIntOrNull()?.takeIf { it in 0..1 } ?: return badArgs()
                stripRev[slot] = rev == 1; saves++; ack(); emitConfig()
            }
            "TEST_STRIP" -> {
                val slot = existingStrip(args, 1) ?: return noStrip(cmd)
                testStrip = slot
                testFramesTotal = (streamFps * 3).coerceAtLeast(1)
                testFramesLeft = testFramesTotal
                ack()
            }

            "CPRESET_LIST" -> {
                for (slot in 1..8) emitCPreset(slot)
                _lines.emit("CPRESET_END")
            }
            "CPRESET_SAVE" -> {
                if (args.size != 9) return badArgs()
                val slot = args[0].toIntOrNull()?.takeIf { it in 1..8 } ?: return badArgs()
                val presetName = args[1].lowercase()
                if (!presetName.matches(Regex("[a-z0-9_]{1,12}"))) return badArgs()
                val nums = args.drop(2).map { it.toIntOrNull() ?: return badArgs() }
                val valid = nums[0] in 0..11 && nums.subList(1, 4).all { it in 0..255 } &&
                    nums.subList(4, 7).all { it in 0..100 }
                if (!valid) return badArgs()
                cpresets[slot] = "$presetName|" + nums.joinToString("|")
                saves++; ack(); emitCPreset(slot)
            }
            "CPRESET_APPLY" -> {
                val v = ints(1, 1..8) ?: return badArgs()
                val saved = cpresets[v[0]] ?: return _lines.emit("ERROR|EMPTY_SLOT|$cmd")
                val f = saved.split("|")
                deskEffectId = f[1].toInt()
                deskColor = intArrayOf(f[2].toInt(), f[3].toInt(), f[4].toInt())
                deskBright = f[5].toInt(); deskSpeed = f[6].toInt(); deskIntensity = f[7].toInt()
                deskOn = true
                ack(); emitState()
            }
            "CPRESET_DELETE" -> {
                val v = ints(1, 1..8) ?: return badArgs()
                cpresets.remove(v[0]); saves++; ack(); emitCPreset(v[0])
            }

            "STREAM" -> when (args.firstOrNull()?.uppercase()) {
                "ON" -> {
                    val fps = if (args.size == 1) 12 else args.getOrNull(1)?.toIntOrNull()
                    if (args.size > 2 || fps == null || fps !in 1..30) return badArgs()
                    streamFps = fps; ack(); startStreaming()
                }
                "OFF" -> {
                    if (args.size != 1) return badArgs()
                    streamJob?.cancel(); streamJob = null; ack()
                }
                else -> badArgs()
            }
            "OTA_BEGIN" -> {
                val size = args.getOrNull(0)?.toIntOrNull()?.takeIf { it > 0 }
                if (args.size != 2 || size == null) return badArgs()
                otaTotal = size
                otaReceived = 0
                streamJob?.cancel(); streamJob = null
                _lines.emit("OTA|READY|$OTA_BLOCK")
            }
            else -> _lines.emit("ERROR|UNKNOWN_CMD|$cmd")
        }
    }

    /** Slot index of the strip named by the first of [count] arguments, or null when there is no such strip. */
    private fun existingStrip(args: List<String>, count: Int): Int? {
        if (args.size != count) return null
        val slot = (args[0].toIntOrNull() ?: return null) - 1
        return slot.takeIf { it in 0 until SLOTS && stripPins[it] != 0 }
    }

    private suspend fun noStrip(cmd: String) = _lines.emit("ERROR|NO_STRIP|$cmd")

    private fun factoryReset() {
        bedOn = true; bedColor = intArrayOf(255, 120, 50); bedBright = 40; bedFadeMs = 3000
        deskOn = true; deskColor = intArrayOf(0, 120, 255); deskBright = 60
        deskEffectId = 0; deskSpeed = 20; deskIntensity = 70
        stripPins = intArrayOf(25, 26, 27, 32, 0, 0, 0, 0)
        stripLens = intArrayOf(40, 40, 60, 55, 0, 0, 0, 0)
        stripDesk = booleanArrayOf(false, false, true, true, false, false, false, false)
        stripRev = booleanArrayOf(false, false, false, true, false, false, false, false)
        stripColors = arrayOfNulls(SLOTS)
        stripFx = arrayOfNulls(SLOTS)
        stripBright = IntArray(SLOTS) { 100 }
        cpresets.clear()
        mood = null
        moodBed = false
        saves = 0
    }

    private suspend fun emitState() {
        _lines.emit(
            "STATE|BED=${if (bedOn) 1 else 0},${bedColor.joinToString(",")},$bedBright,$bedFadeMs,$bedLevel" +
                "|DESK=${if (deskOn) 1 else 0},${deskColor.joinToString(",")},$deskBright,$deskEffectId,$deskSpeed,$deskIntensity" +
                "|VERSION=10|MOOD=${mood?.wireId ?: 0}|MOODBED=${if (moodBed) 1 else 0}"
        )
    }

    private suspend fun emitConfig() {
        _lines.emit(
            "CONFIG|LEN=${stripLens.joinToString(",")}" +
                "|REV=${stripRev.joinToString(",") { if (it) "1" else "0" }}|MAX=$maxStrip" +
                "|PIN=${stripPins.joinToString(",")}" +
                "|ZONE=" + (0 until SLOTS).joinToString(",") { if (stripPins[it] == 0) "-" else if (stripDesk[it]) "D" else "B" } +
                "|COL=" + stripColors.joinToString(",") { c -> c?.joinToString("") { "%02X".format(it) } ?: "-" } +
                "|FX=" + stripFx.joinToString(",") { it?.joinToString(":") ?: "-" } +
                "|BRI=" + stripBright.joinToString(",")
        )
    }

    private suspend fun emitCPreset(slot: Int) {
        val saved = cpresets[slot]
        _lines.emit(if (saved != null) "CPRESET|$slot|$saved" else "CPRESET_EMPTY|$slot")
    }

    /** The bed fades towards its target level over BED_FADE milliseconds, reporting STATE on the way. */
    private suspend fun tickFade() {
        uptimeTicks++
        val target = if (bedOn) bedBright else 0
        if (bedLevel == target) return
        val step = if (bedFadeMs <= 0) 100 else ceil(100.0 * FADE_TICK_MS / bedFadeMs).toInt().coerceAtLeast(1)
        bedLevel = if (bedLevel < target) minOf(target, bedLevel + step) else maxOf(target, bedLevel - step)
        emitState()
    }

    // ---- live frames ----

    private fun startStreaming() {
        streamJob?.cancel()
        streamJob = scope.launch {
            while (isActive) {
                delay(1000L / streamFps)
                val frame = mutex.withLock { renderFrame() }
                _lines.emit(frame)
            }
        }
    }

    private fun renderFrame(): String {
        seq = (seq + 1) % 65536
        phase += 0.004 + deskSpeed / 100.0 * 0.05
        moodClock += 1.0 / streamFps
        val playing = mood
        val bytes = ByteArray(stripLens.sum() * 3)
        var offset = 0
        for (strip in 0 until SLOTS) {
            val n = stripLens[strip]
            val own = stripColors[strip]
            val fx = stripFx[strip]
            // a mood plays on the desk strips, and on the bed strips while the bed follows it
            val moodLeds = playing?.takeIf { stripDesk[strip] || moodBed }?.let { MoodRender.frame(it, n, moodClock, it.brightness / 100.0) }
            for (i in 0 until n) {
                val rgb = when {
                    strip == testStrip && testFramesLeft > 0 -> testPixel(i, n)
                    moodLeds != null -> moodLeds[i].let { intArrayOf((it shr 16) and 0xFF, (it shr 8) and 0xFF, it and 0xFF) }
                    !stripDesk[strip] -> scale(own ?: bedColor, bedLevel / 100.0)
                    fx != null -> deskPixel(i, n, fx[0], own ?: deskColor, fx[2])
                    own != null -> scale(own, if (deskOn) deskBright / 100.0 else 0.0)
                    else -> deskPixel(i, n, deskEffectId, deskColor, deskIntensity)
                }.let { lit ->
                    // the strip's own brightness (not during the identify chase)
                    if (stripBright[strip] == 100 || (strip == testStrip && testFramesLeft > 0)) lit
                    else scale(lit, stripBright[strip] / 100.0)
                }
                bytes[offset++] = rgb[0].toByte()
                bytes[offset++] = rgb[1].toByte()
                bytes[offset++] = rgb[2].toByte()
            }
        }
        if (testFramesLeft > 0) testFramesLeft--
        return "FRAME|$seq|" + Base64.getEncoder().encodeToString(bytes)
    }

    /** TEST_STRIP chase: LED 0 red, a white runner travelling from LED 0 to the end over 3 s. */
    private fun testPixel(i: Int, n: Int): IntArray {
        val progress = 1.0 - testFramesLeft.toDouble() / testFramesTotal
        val runner = (progress * n).toInt().coerceAtMost(n - 1)
        return when (i) {
            runner -> intArrayOf(255, 255, 255)
            0 -> intArrayOf(255, 0, 0)
            else -> intArrayOf(0, 0, 0)
        }
    }

    /** One pixel of a desk strip running [effectId] in [color] (the desk effect, or the strip's own). */
    private fun deskPixel(i: Int, n: Int, effectId: Int, color: IntArray, intensity: Int): IntArray {
        if (!deskOn) return intArrayOf(0, 0, 0)
        val level = deskBright / 100.0
        val pos = if (n <= 1) 0.0 else i.toDouble() / n
        return when (effectId) {
            0 -> scale(color, level)
            1 -> scale(color, level * (0.25 + 0.75 * (0.5 + 0.5 * sin(phase * 2 * PI))))
            2 -> scale(palette(RAINBOW, phase), level)
            3 -> scale(color, level * (0.2 + 0.8 * (0.5 + 0.5 * sin((pos * 3 - phase * 4) * 2 * PI))))
            5 -> scale(palette(PALETTES.getValue(5), random.nextDouble()), level * (0.5 + 0.5 * random.nextDouble()))
            else -> {
                val colors = PALETTES[effectId] ?: RAINBOW
                val spread = 0.5 + intensity / 100.0
                scale(palette(colors, pos * spread + phase), level)
            }
        }
    }

    private fun palette(colors: List<IntArray>, t: Double): IntArray {
        val x = (t % 1.0 + 1.0) % 1.0 * colors.size
        val a = colors[x.toInt() % colors.size]
        val b = colors[(x.toInt() + 1) % colors.size]
        val f = x - x.toInt()
        return IntArray(3) { (a[it] + (b[it] - a[it]) * f).toInt() }
    }

    private fun scale(rgb: IntArray, k: Double): IntArray =
        IntArray(3) { (rgb[it] * k).toInt().coerceIn(0, 255) }

    private class Preset(val effectId: Int, val color: IntArray? = null, val brightness: Int? = null)

    companion object {
        private const val FADE_TICK_MS = 200L
        private const val OTA_BLOCK = 4096
        private const val SLOTS = 8
        private val ALLOWED_PINS = listOf(4, 13, 14, 16, 17, 18, 19, 21, 22, 23, 25, 26, 27, 32, 33)
        /** Commands besides BED_… and DESK_… that end a playing mood, like on the light. */
        private val MOOD_ENDERS = setOf("ALL_OFF")

        /** Commands firmware 3.x had and the final firmware answers with an error. */
        private val REMOVED = setOf(
            "DESK_EFFECT", "DESK_SPEED", "DESK_INTENSITY", "PRESET", "LIST_EFFECTS", "LIST_PRESETS",
            "CPRESET_SAVE", "CPRESET_APPLY", "CPRESET_DELETE", "CPRESET_LIST", "STRIP_FX", "STRIP_LENS"
        )

        /** What the simulated light was playing, so a reconnect finds it again like on the real light. */
        private var lastMood: MoodPreset? = null
        private var lastMoodBed = false

        val EFFECTS: Map<String, Int> = linkedMapOf(
            "static" to 0, "breathing" to 1, "color_fade" to 2, "color_wave" to 3,
            "rainbow" to 4, "fire" to 5, "ocean" to 6, "aurora" to 7,
            "sunset" to 8, "galaxy" to 9, "cyberpunk" to 10, "chill" to 11
        )

        private fun c(r: Int, g: Int, b: Int) = intArrayOf(r, g, b)

        private val RAINBOW = listOf(c(255, 0, 0), c(255, 200, 0), c(0, 255, 0), c(0, 255, 255), c(0, 0, 255), c(255, 0, 255))

        private val PALETTES: Map<Int, List<IntArray>> = mapOf(
            4 to RAINBOW,
            5 to listOf(c(255, 30, 0), c(255, 110, 0), c(255, 200, 40)),
            6 to listOf(c(0, 40, 160), c(0, 160, 220), c(0, 220, 180), c(0, 90, 200)),
            7 to listOf(c(0, 255, 140), c(60, 120, 255), c(170, 60, 255), c(0, 200, 200)),
            8 to listOf(c(255, 90, 0), c(255, 40, 90), c(160, 40, 160), c(255, 150, 40)),
            9 to listOf(c(30, 0, 90), c(110, 40, 220), c(10, 10, 60), c(200, 120, 255)),
            10 to listOf(c(255, 0, 180), c(0, 240, 255), c(120, 0, 255)),
            11 to listOf(c(255, 150, 90), c(255, 110, 150), c(150, 130, 255))
        )

        private val PRESETS: Map<String, Preset> = linkedMapOf(
            "ocean" to Preset(6), "aurora" to Preset(7),
            "forest" to Preset(3, c(30, 180, 60)), "sunset" to Preset(8), "fire" to Preset(5),
            "ice" to Preset(3, c(140, 220, 255)), "galaxy" to Preset(9),
            "midnight" to Preset(1, c(20, 30, 120)), "purple_dream" to Preset(1, c(150, 60, 255)),
            "deep_space" to Preset(9), "neon" to Preset(10), "cyberpunk" to Preset(10),
            "gaming" to Preset(4), "movie" to Preset(0, c(255, 90, 30), 25), "party" to Preset(4),
            "arcade" to Preset(10), "chill" to Preset(11), "focus" to Preset(0, c(255, 255, 255)),
            "work" to Preset(0, c(255, 240, 220)), "reading" to Preset(0, c(255, 200, 140)),
            "calm" to Preset(1, c(90, 140, 255)), "night" to Preset(0, c(255, 40, 0), 10)
        )

        private val HELP: List<Pair<String, List<Pair<String, String>>>> = listOf(
            "SYSTEM" to listOf(
                "PING" to "Check connection", "HELP [cmd]" to "List commands",
                "GET_STATE" to "Current light state", "GET_CONFIG" to "Strip lengths and directions",
                "GET_INFO" to "Firmware and protocol version", "STATUS" to "Uptime and memory",
                "ALL_OFF" to "Turn everything off", "FACTORY_RESET" to "Restore default settings"
            ),
            "BED" to listOf(
                "BED_ON" to "Fade the bed light in", "BED_OFF" to "Fade the bed light out",
                "BED_COLOR r g b" to "Colour 0-255", "BED_BRIGHTNESS n" to "Brightness 0-100",
                "BED_FADE ms" to "Fade time 0-60000"
            ),
            "DESK" to listOf(
                "DESK_ON" to "Turn the desk on", "DESK_OFF" to "Turn the desk off",
                "DESK_COLOR r g b" to "Static colour 0-255", "DESK_BRIGHTNESS n" to "Brightness 0-100",
                "DESK_SPEED n" to "Effect speed 0-100", "DESK_INTENSITY n" to "Effect intensity 0-100",
                "DESK_EFFECT name" to "See LIST_EFFECTS", "PRESET name" to "See LIST_PRESETS",
                "LIST_EFFECTS" to "Effect names", "LIST_PRESETS" to "Preset names"
            ),
            "STRIPS" to listOf(
                "STRIP_LEN strip len" to "LED count of strip 1-4", "STRIP_LENS a b c d" to "All four LED counts",
                "STRIP_REVERSE strip 0|1" to "Reverse strip direction", "TEST_STRIP strip" to "3 s chase on one strip",
                "STRIP_BRIGHT strip 0-100" to "Own brightness of one strip"
            ),
            "CUSTOM PRESETS" to listOf(
                "CPRESET_LIST" to "List the 8 slots",
                "CPRESET_SAVE slot name fx r g b bri spd int" to "Save a slot",
                "CPRESET_APPLY slot" to "Apply a slot", "CPRESET_DELETE slot" to "Clear a slot"
            ),
            "MOOD LIGHT" to listOf(
                "MOOD_COLORS rrggbb …" to "Up to 6 colours for the next MOOD_PLAY",
                "MOOD_PLAY id fx bri ms spd sat" to "Blend the desk to the mood", "MOOD_OFF" to "Back to the desk light",
                "MOOD_BED 0|1" to "1 = the bed plays the mood too"
            ),
            "STREAM" to listOf("STREAM ON [fps]" to "Send live FRAMEs (1-30 fps)", "STREAM OFF" to "Stop live FRAMEs")
        )
    }
}
