package com.mediakraft.roomlights.data

import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.Rgb
import com.mediakraft.roomlights.protocol.StripFx
import com.mediakraft.roomlights.protocol.StripInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

fun Rgb.toInt(): Int = (r shl 16) or (g shl 8) or b
fun Int.toRgb(): Rgb = Rgb((this shr 16) and 0xFF, (this shr 8) and 0xFF, this and 0xFF)

/** The effect one desk strip runs by itself inside a [DeskPreset]. */
@Serializable
data class StripEffect(val effectId: Int, val speed: Int = 40, val intensity: Int = 60)

/**
 * A desk look saved on the phone: the effect of the whole desk plus, for every desk strip that
 * should not run it, that strip's own colour or own effect. Colours are 0xRRGGBB.
 */
@Serializable
data class DeskPreset(
    val id: Long,
    val name: String,
    val effectId: Int = 0,
    val color: Int = 0x0078FF,
    val brightness: Int = 60,
    val speed: Int = 20,
    val intensity: Int = 70,
    /** Own colour per desk strip (slot number of the CONFIG); a strip without an entry runs the effect. */
    val stripColors: Map<Int, Int> = emptyMap(),
    /**
     * Own effect per desk strip (firmware 3.2+). Static and breathing use the strip's entry in
     * [stripColors], or the desk [color] when it has none.
     */
    val stripEffects: Map<Int, StripEffect> = emptyMap()
) {
    /**
     * The commands that put this preset on the light. [deskStrips] are the strips that can take
     * an own colour (empty on firmware 3.0); [canStripFx] says whether they can take an own effect.
     * A strip that already is what the preset wants is skipped.
     */
    fun commands(deskStrips: List<StripInfo>, canStripFx: Boolean = true): List<String> = buildList {
        val c = color.toRgb()
        add(Cmd.deskColor(c.r, c.g, c.b)) // also switches to static
        Cmd.EFFECT_NAMES.getOrNull(effectId)?.takeIf { effectId != 0 }?.let { add(Cmd.deskEffect(it)) }
        add(Cmd.deskBrightness(brightness))
        add(Cmd.deskSpeed(speed))
        add(Cmd.deskIntensity(intensity))
        for (strip in deskStrips) {
            val fx = stripEffects[strip.number]?.let { StripFx(it.effectId, it.speed, it.intensity) }
            val name = fx?.let { Cmd.EFFECT_NAMES.getOrNull(it.effectId) }
            if (canStripFx && fx != strip.fx) {
                add(if (fx == null || name == null) Cmd.stripFxOff(strip.number) else Cmd.stripFx(strip.number, name, fx.speed, fx.intensity))
            }
            val wanted = stripColors[strip.number]?.toRgb()
            if (wanted == strip.color) continue
            add(if (wanted == null) Cmd.stripColorOff(strip.number) else Cmd.stripColor(strip.number, wanted.r, wanted.g, wanted.b))
        }
        add(Cmd.deskOn())
    }

    /** What strip [number] shows, as colours for a preview bar (one colour = solid). */
    fun previewColors(number: Int): List<Int> {
        val own = stripColors[number]
        val fx = stripEffects[number]
        return when {
            fx != null -> effectColors(fx.effectId, own ?: color)
            own != null -> listOf(own)
            else -> effectColors(effectId, color)
        }
    }

    companion object {
        const val MAX_NAME = 20
        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(serializer())

        fun listToJson(presets: List<DeskPreset>): String = json.encodeToString(listSerializer, presets)

        /** Returns an empty list when the text is not a usable preset list. */
        fun listFromJson(text: String): List<DeskPreset> = try {
            json.decodeFromString(listSerializer, text)
        } catch (e: Exception) {
            emptyList()
        }

        /** Rough colours of an effect, for previews only. Static and breathing use the desk [color]. */
        fun effectColors(effectId: Int, color: Int): List<Int> = when (effectId) {
            2 -> listOf(0xFF0050, 0x0064FF, 0x00FFA0, 0xB400FF)
            3 -> listOf(0x0050FF, 0x00FFFF, 0x7800FF, 0xFF00B4)
            4 -> listOf(0xFF0000, 0xFFD000, 0x00FF40, 0x00B0FF, 0xA000FF)
            5 -> listOf(0xB01000, 0xFF5000, 0xFFC020)
            6 -> listOf(0x000A3C, 0x003CB4, 0x00B4FF, 0x00FFC8)
            7 -> listOf(0x00C850, 0x00A0A0, 0x7800C8)
            8 -> listOf(0xFFB450, 0xFF4614, 0xB41450, 0x320A64)
            9 -> listOf(0x050014, 0x3C008C, 0x7800A0)
            10 -> listOf(0x00DCFF, 0x0A0014, 0xFF0096)
            11 -> listOf(0x0050A0, 0x00A0A0, 0x5028B4)
            else -> listOf(color)
        }
    }
}
