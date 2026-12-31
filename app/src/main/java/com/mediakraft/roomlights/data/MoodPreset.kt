package com.mediakraft.roomlights.data

import com.mediakraft.roomlights.protocol.Cmd
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

/**
 * The effects of the mood light. [wire] is the name MOOD_PLAY takes; the light draws the effect
 * itself. To add one: an entry here, the same name in the firmware's MOOD_NAMES, and its
 * drawing in the firmware's renderMood and in [MoodRender].
 */
enum class MoodEffect(val wire: String, val label: String, val usesSpeed: Boolean = true) {
    SOLID("solid", "Solid", usesSpeed = false),
    FADE("fade", "Smooth Fade"),
    GRADIENT("gradient", "Gradient", usesSpeed = false),
    BREATHING("breathing", "Breathing"),
    PULSE("pulse", "Pulse"),
    FIRE("fire", "Fire"),
    OCEAN("ocean", "Ocean"),
    RAINBOW("rainbow", "Rainbow"),
    CYCLE("cycle", "Color Cycle"),
    RUNNING("running", "Running Lights");

    companion object {
        fun fromWire(wire: String): MoodEffect = entries.firstOrNull { it.wire == wire } ?: FADE
    }
}

/**
 * A mood saved on the phone: everything the light needs to play it. Colours are 0xRRGGBB.
 * The light plays it on the desk strips until a desk control is used; the bed joins in only
 * while it is set to follow the mood.
 */
@Serializable
data class MoodPreset(
    val id: Long,
    val name: String,
    val colors: List<Int> = listOf(0xFF6B35, 0xFF3D81, 0x6C2BD9),
    val brightness: Int = 65,
    val transitionMs: Int = 2000,
    /** [MoodEffect.wire]; kept as text so a preset with an effect this version does not know still loads. */
    val effect: String = MoodEffect.FADE.wire,
    val speed: Int = 50,
    val saturation: Int = 100
) {
    val moodEffect: MoodEffect get() = MoodEffect.fromWire(effect)

    /** The number the light reports back in STATE while this mood plays (1..65535). */
    val wireId: Int get() = Math.floorMod(id, 65535L).toInt() + 1

    /** The two command lines that start this mood: its colours, then how to play them. */
    fun commands(): List<String> = listOf(
        Cmd.moodColors(colors.ifEmpty { listOf(0xFFFFFF) }),
        Cmd.moodPlay(wireId, moodEffect.wire, brightness, transitionMs, speed, saturation)
    )

    companion object {
        const val MAX_NAME = 20
        const val MAX_COLORS = 6
        const val MAX_TRANSITION_MS = 60_000

        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(serializer())

        fun listToJson(presets: List<MoodPreset>): String = json.encodeToString(listSerializer, presets)

        /** Returns an empty list when the text is not a usable preset list. */
        fun listFromJson(text: String): List<MoodPreset> = try {
            json.decodeFromString(listSerializer, text)
        } catch (e: Exception) {
            emptyList()
        }

        /** One plain colour on every strip: what the desk's colour tab used to do. */
        private val Solid = MoodPreset(11, "Solid", listOf(0xFFAA5A), 60, 1000, MoodEffect.SOLID.wire, 50, 100)
        private val Running = MoodPreset(12, "Running Lights", listOf(0x00B4FF, 0xFF2D95, 0xFFC800), 70, 1000, MoodEffect.RUNNING.wire, 55, 100)

        /** What a new install starts with: five to begin with, any number more can be made in the app. */
        val Defaults: List<MoodPreset> = listOf(
            MoodPreset(4, "Forest", listOf(0x0A5A1E, 0x28B43C, 0x96C828), 50, 4000, MoodEffect.BREATHING.wire, 25, 100),
            Solid,
            MoodPreset(10, "Rainbow", listOf(0xFF0000, 0x00FF00, 0x0000FF), 70, 2000, MoodEffect.RAINBOW.wire, 55, 100),
            MoodPreset(3, "Fire", listOf(0xFF1E00, 0xFF7800, 0xFFC83C), 70, 2000, MoodEffect.FIRE.wire, 60, 100),
            Running
        )

        /** [Defaults] changed over time: a list saved by an older version is brought up to date once. */
        const val SEED_VERSION = 3

        /** The examples that were added to [Defaults] after version [seed]. */
        fun addedSince(seed: Int): List<MoodPreset> = buildList {
            if (seed < 2) add(Solid)
            if (seed < 3) add(Running)
        }

        /**
         * The examples that were dropped from [Defaults] after version [seed], as id to name.
         * One of these is only taken out of a saved list while it still has that name: a preset
         * the user renamed is theirs.
         */
        fun retiredSince(seed: Int): Map<Long, String> =
            if (seed < 3) mapOf(1L to "Sunset", 2L to "Ocean", 5L to "Ice", 6L to "Galaxy", 7L to "Candle", 8L to "Purple Dream", 9L to "Party")
            else emptyMap()

        /** "Orange → Pink → Purple" */
        fun colorNames(colors: List<Int>): String = colors.joinToString(" → ") { colorName(it) }

        fun colorName(rgb: Int): String {
            val r = (rgb shr 16) and 0xFF
            val g = (rgb shr 8) and 0xFF
            val b = rgb and 0xFF
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            if (max < 40) return "Black"
            val sat = (max - min).toDouble() / max
            if (sat < 0.18) return if (max > 200) "White" else "Grey"
            val d = (max - min).toDouble()
            val hue = (60.0 * when (max) {
                r -> ((g - b) / d + 6) % 6
                g -> (b - r) / d + 2
                else -> (r - g) / d + 4
            })
            val name = when {
                hue < 12 || hue >= 345 -> "Red"
                hue < 40 -> "Orange"
                hue < 68 -> "Yellow"
                hue < 95 -> "Lime"
                hue < 150 -> "Green"
                hue < 172 -> "Teal"
                hue < 200 -> "Cyan"
                hue < 250 -> "Blue"
                hue < 290 -> "Purple"
                hue < 325 -> "Magenta"
                else -> "Pink"
            }
            return if (sat < 0.45 && max > 200) "Light ${name.lowercase()}" else name
        }
    }
}

/**
 * Draws a mood the way the light does, for the previews in the app (and the simulated light).
 * Same colour stepping, speeds and curves as the firmware's renderMood; fire and ocean are
 * random on the light, so here they only look alike.
 */
object MoodRender {
    /** Seconds one colour step takes: 20 s at speed 0, 4 s at 50, 0.8 s at 100. */
    fun period(speed: Int): Double = 20.0 * 0.04.pow(speed.coerceIn(0, 100) / 100.0)

    /**
     * One 0xRRGGBB per LED at [timeSec]. [level] is how bright the result is drawn (0..1);
     * the breathing and pulse effects dim it further.
     */
    fun frame(preset: MoodPreset, leds: Int, timeSec: Double, level: Double): IntArray {
        val colors = preset.colors.ifEmpty { listOf(0xFFFFFF) }
        val n = colors.size
        val effect = preset.moodEffect
        val sat = preset.saturation.coerceIn(0, 100) / 100.0
        val t = timeSec / period(preset.speed)

        val gain = when (effect) {
            MoodEffect.BREATHING -> {
                val w = (exp(sin(t * 2 * PI)) - 0.36788) * 0.42546
                val v = 1.0 - 0.7 * (1.0 - w)
                v * v
            }
            MoodEffect.PULSE -> {
                val x = frac(t * 2)
                var env = if (x < 0.1) x / 0.1 else exp(-4.0 * (x - 0.1))
                env = env * env * (3 - 2 * env)
                0.08 + 0.92 * env
            }
            else -> 1.0
        }
        val k = level * gain
        val flat = at(colors, frac(t / n), wrap = true, sat = sat)

        return IntArray(leds) { i ->
            val c = when (effect) {
                MoodEffect.SOLID -> at(colors, 0.0, wrap = false, sat = sat)
                MoodEffect.GRADIENT -> at(colors, if (leds > 1) i.toDouble() / (leds - 1) else 0.0, wrap = false, sat = sat)
                MoodEffect.CYCLE -> at(colors, frac(i.toDouble() / leds + t / n), wrap = true, sat = sat)
                MoodEffect.RAINBOW -> saturate(hue(frac(i.toDouble() / leds + t / 3)), sat)
                MoodEffect.OCEAN -> at(colors, wobble(i * 0.16, timeSec * (0.25 + preset.speed / 60.0)), wrap = false, sat = sat)
                MoodEffect.FIRE -> {
                    // a bed of embers along the whole strip: a slow uneven draught, and sparks
                    // that flare up at random places and die down again
                    val draught = noise(i * 0.22, timeSec * 0.9, seed = 11)
                    val spark = ((noise(i * 0.55, timeSec * (2.5 + preset.speed / 25.0), seed = 47) - 0.55) * 2.4).coerceAtLeast(0.0)
                    val heat = (0.5 * draught + spark).coerceIn(0.0, 1.0)
                    scale(at(colors, heat, wrap = false, sat = sat), 0.18 + 0.82 * heat * heat)
                }
                MoodEffect.RUNNING -> {
                    // one band of light every 10 LEDs, each band in the next colour
                    val pos = i / 10.0 - t * 4
                    val band = floor(pos)
                    val w = sin((pos - band) * PI)
                    scale(saturate(colors[Math.floorMod(band.toInt(), n)], sat), w * w)
                }
                else -> flat
            }
            scale(c, k)
        }
    }

    private fun frac(v: Double) = v - floor(v)

    private fun hash(n: Int): Double {
        var x = n * 374761393
        x = (x xor (x ushr 13)) * 1274126177
        x = x xor (x ushr 16)
        return (x and 0xFFFF) / 65535.0
    }

    /** Smooth random value 0..1 over place [x] and time [t]: never repeats the way a sine does. */
    private fun noise(x: Double, t: Double, seed: Int): Double {
        val xi = floor(x).toInt()
        val ti = floor(t).toInt()
        val u = (x - xi).let { it * it * (3 - 2 * it) }
        val v = (t - ti).let { it * it * (3 - 2 * it) }
        fun corner(dx: Int, dt: Int) = hash((xi + dx) * 7919 + (ti + dt) * 104729 + seed)
        val a = corner(0, 0) + (corner(1, 0) - corner(0, 0)) * u
        val b = corner(0, 1) + (corner(1, 1) - corner(0, 1)) * u
        return a + (b - a) * v
    }

    /** Smooth value 0..1 that drifts with place [x] and time [t]. */
    private fun wobble(x: Double, t: Double): Double =
        ((sin(x + t * 1.3) + sin(x * 2.3 - t * 0.7 + 1.7) + sin(x * 0.6 + t * 0.4 + 4.1)) / 6.0 + 0.5).coerceIn(0.0, 1.0)

    /** Colour at [pos] 0..1 of [colors]. [wrap] = the last colour runs back into the first. */
    private fun at(colors: List<Int>, pos: Double, wrap: Boolean, sat: Double): Int {
        val n = colors.size
        if (n == 1) return saturate(colors[0], sat)
        val x = pos * (if (wrap) n else n - 1)
        var k = x.toInt()
        var f = x - k
        if (!wrap && k >= n - 1) {
            k = n - 2
            f = 1.0
        }
        k %= n
        val a = colors[k]
        val b = colors[(k + 1) % n]
        fun channel(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * f + 0.5).toInt().coerceIn(0, 255)
        }
        return saturate((channel(16) shl 16) or (channel(8) shl 8) or channel(0), sat)
    }

    private fun saturate(rgb: Int, sat: Double): Int {
        if (sat >= 1.0) return rgb
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val grey = (r * 77 + g * 150 + b * 29) shr 8
        fun mix(c: Int) = (grey + (c - grey) * sat).toInt().coerceIn(0, 255)
        return (mix(r) shl 16) or (mix(g) shl 8) or mix(b)
    }

    private fun scale(rgb: Int, k: Double): Int {
        fun channel(shift: Int) = (((rgb shr shift) and 0xFF) * k).toInt().coerceIn(0, 255)
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /** Full-colour hue wheel, [h] 0..1. */
    private fun hue(h: Double): Int {
        val x = h * 6
        val f = x - floor(x)
        val up = (f * 255).toInt()
        val down = 255 - up
        val (r, g, b) = when (x.toInt() % 6) {
            0 -> Triple(255, up, 0)
            1 -> Triple(down, 255, 0)
            2 -> Triple(0, 255, up)
            3 -> Triple(0, down, 255)
            4 -> Triple(up, 0, 255)
            else -> Triple(255, 0, down)
        }
        return (r shl 16) or (g shl 8) or b
    }
}
