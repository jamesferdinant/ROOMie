package com.mediakraft.roomlights.data

/** Where a firmware update stands. Shown on the Device tab. */
sealed class FirmwareUpdate {
    object Idle : FirmwareUpdate()

    /** [confirmed] bytes have been written to flash by the light. */
    data class Running(val confirmed: Int, val total: Int) : FirmwareUpdate()

    /** The light verified the image and is restarting into it. */
    object Done : FirmwareUpdate()

    /** [code] is what the light said (OTA|ERROR|code) or one of the app's own codes. */
    data class Failed(val code: String) : FirmwareUpdate() {
        val text: String get() = FirmwareImage.explain(code)
    }
}

object FirmwareImage {
    /** Largest file the picker reads: the whole flash chip of the light is 4 MB. */
    const val MAX_BYTES = 4 * 1024 * 1024

    /** The Bluetooth + LED firmware is around 1 MB; anything this small is the bootloader or partition table. */
    const val MIN_BYTES = 64 * 1024

    private const val ESP_IMAGE_MAGIC = 0xE9.toByte()

    /** Null when [bytes] looks like an ESP32 application image, otherwise why it does not. */
    fun problem(bytes: ByteArray): String? = when {
        bytes.isEmpty() -> "That file is empty."
        bytes[0] != ESP_IMAGE_MAGIC ->
            "That is not an ESP32 firmware file. Use the plain .ino.bin from Sketch → Export Compiled Binary " +
                "(not the bootloader, partitions or merged file)."
        bytes.size < MIN_BYTES ->
            "That file is too small to be the light's firmware (${bytes.size / 1024} KB). " +
                "Use the plain .ino.bin, not the bootloader."
        else -> null
    }

    fun explain(code: String): String = when (code) {
        "CRC_MISMATCH" -> "The file was damaged on the way to the light. The light kept its current firmware — try again."
        "VERIFY_FAILED" -> "The light rejected the file after receiving it. Is it a build for the ESP32 DevKit?"
        "WRITE_FAILED" -> "The light could not write the update to its flash memory."
        "TIMEOUT" -> "The light stopped receiving data. Keep the phone close to it and try again."
        "NO_REPLY" -> "The light did not answer. Keep the phone close to it and try again."
        "TOO_BIG_OR_BEGIN_FAILED" -> "The file is too big for the light's update partition."
        "NO_OTA_PARTITION" ->
            "This light has no update partition. Flash it once by USB with Partition Scheme " +
                "\"Minimal SPIFFS (1.9MB APP with OTA)\"."
        "BT_ONLY" -> "Firmware updates only work over Bluetooth."
        "BAD_ARGS", "BAD_REPLY", "UNKNOWN_COMMAND" -> "The light did not understand the update request ($code)."
        "CONNECTION_LOST", "DISCONNECTED" -> "The connection dropped during the update. The light kept its current firmware."
        "INTERRUPTED" -> "The update was interrupted. The light kept its current firmware."
        else -> "Update failed ($code)."
    }
}
