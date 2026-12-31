package com.mediakraft.roomlights.protocol

import java.util.Base64

object FrameDecoder {
    fun decode(seq: Int, base64Str: String, stripLengths: List<Int>): LedFrame? {
        return try {
            val bytes = Base64.getDecoder().decode(base64Str.trim())
            val expectedBytes = stripLengths.sum() * 3
            if (bytes.size != expectedBytes) {
                return null
            }
            var offset = 0
            val strips = mutableListOf<IntArray>()
            for (len in stripLengths) {
                val rgbArray = IntArray(len)
                for (i in 0 until len) {
                    val r = bytes[offset].toInt() and 0xFF
                    val g = bytes[offset + 1].toInt() and 0xFF
                    val b = bytes[offset + 2].toInt() and 0xFF
                    // Pack as ARGB or RGB int (0xFF000000 | (r << 16) | (g << 8) | b)
                    val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    rgbArray[i] = color
                    offset += 3
                }
                strips.add(rgbArray)
            }
            LedFrame(seq, strips)
        } catch (e: Exception) {
            null
        }
    }
}
