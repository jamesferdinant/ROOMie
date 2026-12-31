package com.mediakraft.roomlights.data

import com.mediakraft.roomlights.protocol.Cmd

/**
 * Turns single strips on and off. The light has no per-strip power command, so "off" is
 * STRIP_LEN <strip> 0 and "on" is STRIP_LEN with the last non-zero length seen for that strip.
 */
class StripPower(initial: List<Int> = listOf(0, 0, 0, 0)) {
    companion object {
        /** Used when a strip is off and its real length was never seen. */
        const val FALLBACK_LENGTH = 30

        fun parse(csv: String?): List<Int>? =
            csv?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.takeIf { it.size >= 4 }
    }

    var onLengths: List<Int> = initial
        private set

    /** Remembers every non-zero length from a CONFIG (one per strip slot). Returns true when something new was learned. */
    fun observe(configLengths: List<Int>): Boolean {
        if (configLengths.size < 4) return false
        val merged = configLengths.mapIndexed { i, len -> if (len > 0) len else onLengths.getOrElse(i) { 0 } }
        val changed = merged != onLengths
        onLengths = merged
        return changed
    }

    /** The command that turns one strip (slot number, 1-based) on or off. */
    fun command(strip: Int, on: Boolean): String {
        val length = if (on) onLengths.getOrNull(strip - 1)?.takeIf { it > 0 } ?: FALLBACK_LENGTH else 0
        return Cmd.stripLen(strip, length)
    }

    fun toCsv(): String = onLengths.joinToString(",")
}
