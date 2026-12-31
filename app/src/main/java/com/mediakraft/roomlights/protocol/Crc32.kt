package com.mediakraft.roomlights.protocol

import java.util.zip.CRC32

object Crc32 {
    fun compute(bytes: ByteArray): String {
        val crc = CRC32()
        crc.update(bytes, 0, bytes.size)
        return String.format("%08X", crc.value)
    }

    fun compute(bytes: ByteArray, offset: Int, length: Int): String {
        val crc = CRC32()
        crc.update(bytes, offset, length)
        return String.format("%08X", crc.value)
    }
}
