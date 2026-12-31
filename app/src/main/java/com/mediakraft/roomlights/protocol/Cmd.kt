package com.mediakraft.roomlights.protocol

object Cmd {
    /** Effect names by effect id (STATE reports the id, DESK_EFFECT takes the name). */
    val EFFECT_NAMES = listOf(
        "static", "breathing", "color_fade", "color_wave", "rainbow", "fire",
        "ocean", "aurora", "sunset", "galaxy", "cyberpunk", "chill"
    )

    private fun validate(cmd: String): String {
        require(cmd.length <= 63) { "Command exceeds 63 characters: $cmd" }
        return cmd
    }

    // System / Info
    fun ping() = validate("PING")
    fun help() = validate("HELP")
    fun help(command: String) = validate("HELP $command")
    fun listEffects() = validate("LIST_EFFECTS")
    fun listPresets() = validate("LIST_PRESETS")
    fun getState() = validate("GET_STATE")
    fun getConfig() = validate("GET_CONFIG")
    fun getInfo() = validate("GET_INFO")
    fun status() = validate("STATUS")
    fun allOff() = validate("ALL_OFF")
    fun factoryReset() = validate("FACTORY_RESET")

    // Bed
    fun bedOn() = validate("BED_ON")
    fun bedOff() = validate("BED_OFF")
    fun bedColor(r: Int, g: Int, b: Int) = validate("BED_COLOR $r $g $b")
    fun bedBrightness(brightness: Int) = validate("BED_BRIGHTNESS $brightness")
    fun bedFade(ms: Int) = validate("BED_FADE $ms")

    // Desk
    fun deskOn() = validate("DESK_ON")
    fun deskOff() = validate("DESK_OFF")
    fun deskColor(r: Int, g: Int, b: Int) = validate("DESK_COLOR $r $g $b")
    fun deskBrightness(brightness: Int) = validate("DESK_BRIGHTNESS $brightness")
    fun deskSpeed(speed: Int) = validate("DESK_SPEED $speed")
    fun deskIntensity(intensity: Int) = validate("DESK_INTENSITY $intensity")
    fun deskEffect(name: String) = validate("DESK_EFFECT ${name.lowercase()}")
    fun preset(name: String) = validate("PRESET ${name.lowercase()}")

    // Strips
    fun stripLen(strip: Int, len: Int) = validate("STRIP_LEN $strip $len")
    fun stripLens(bed1: Int, bed2: Int, desk1: Int, desk2: Int) = validate("STRIP_LENS $bed1 $bed2 $desk1 $desk2")
    fun stripReverse(strip: Int, reverse: Int) = validate("STRIP_REVERSE $strip $reverse")
    fun testStrip(strip: Int) = validate("TEST_STRIP $strip")

    // Strips, firmware 3.1+ (the light restarts after STRIP_ADD and STRIP_DEL)
    fun stripAdd(pin: Int, len: Int, zone: Zone) = validate("STRIP_ADD $pin $len ${zone.name}")
    fun stripDel(strip: Int) = validate("STRIP_DEL $strip")
    /** Firmware 3.1.1+. A pin that another strip uses is swapped with it; the light restarts. */
    fun stripPin(strip: Int, pin: Int) = validate("STRIP_PIN $strip $pin")
    fun stripZone(strip: Int, zone: Zone) = validate("STRIP_ZONE $strip ${zone.name}")
    fun stripColor(strip: Int, r: Int, g: Int, b: Int) = validate("STRIP_COLOR $strip $r $g $b")
    /** The strip shows the colour of its zone (BED / DESK) again. */
    fun stripColorOff(strip: Int) = validate("STRIP_COLOR $strip OFF")

    /** Firmware 3.4+: one strip's own brightness, as a percentage of the brightness of its zone. */
    fun stripBright(strip: Int, percent: Int) = validate("STRIP_BRIGHT $strip $percent")

    /** Firmware 3.2+: one desk strip runs its own effect. */
    fun stripFx(strip: Int, effect: String, speed: Int, intensity: Int) =
        validate("STRIP_FX $strip ${effect.lowercase()} $speed $intensity")
    /** The strip runs the effect of the whole desk again. */
    fun stripFxOff(strip: Int) = validate("STRIP_FX $strip OFF")

    // Custom Presets
    fun cpresetSave(
        slot: Int,
        name: String,
        effectId: Int,
        r: Int,
        g: Int,
        b: Int,
        bright: Int,
        speed: Int,
        intensity: Int
    ) = validate("CPRESET_SAVE $slot ${name.lowercase()} $effectId $r $g $b $bright $speed $intensity")

    fun cpresetApply(slot: Int) = validate("CPRESET_APPLY $slot")
    fun cpresetDelete(slot: Int) = validate("CPRESET_DELETE $slot")
    fun cpresetList() = validate("CPRESET_LIST")

    // Mood light, firmware 3.3+ (two lines, because one line holds 63 characters)
    /** The colours (0xRRGGBB, at most 6) the next [moodPlay] uses. */
    fun moodColors(colors: List<Int>) =
        validate("MOOD_COLORS " + colors.take(6).joinToString(" ") { "%06X".format(it and 0xFFFFFF) })

    /** Blends all strips to the mood within [transitionMs]; the light reports [id] in STATE while it plays. */
    fun moodPlay(id: Int, effect: String, brightness: Int, transitionMs: Int, speed: Int, saturation: Int) =
        validate("MOOD_PLAY $id ${effect.lowercase()} $brightness $transitionMs $speed $saturation")

    /** The desk shows the desk light again. */
    fun moodOff() = validate("MOOD_OFF")

    /** Firmware 3.5+: whether the bed strips play the mood too, instead of being the bed light. */
    fun moodBed(follow: Boolean) = validate("MOOD_BED ${if (follow) 1 else 0}")

    // Wi-Fi + live sync, firmware 5.0+
    /** Hands the home Wi-Fi to the light. Name and password go as hex, so the line may be longer than 63. */
    fun wifiSet(ssid: String, password: String): String {
        fun hex(s: String) = s.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(it) }
        return if (password.isEmpty()) "WIFI_SET ${hex(ssid)}" else "WIFI_SET ${hex(ssid)} ${hex(password)}"
    }
    fun wifiForget() = validate("WIFI_FORGET")
    fun getWifi() = validate("GET_WIFI")
    /** Ends screen / music sync; the sender is ignored until it is started again. */
    fun liveStop() = validate("LIVE_STOP")
    /** The phone's share (0-100 %) of the brightness the PC / music sends. */
    fun liveBri(percent: Int) = validate("LIVE_BRI ${percent.coerceIn(0, 100)}")
    /** Screen sync settings; the light passes them on to the PC app. */
    fun syncSet(s: SyncSettings) = validate("SYNC_SET mode=${s.mode} area=${s.area} lock=${s.lock} speed=${s.speed}")
    /** On Bluetooth because the Wi-Fi was not there: the light restarts and tries the Wi-Fi again. */
    fun wifiRetry() = validate("WIFI_RETRY")
    /** Firmware 5.2+: Wi-Fi off, Bluetooth until WIFI_RETRY (for a phone that cannot use the Wi-Fi, e.g. a VPN). */
    fun btMode() = validate("BT_MODE")

    // Live Stream
    fun streamOn(fps: Int) = validate("STREAM ON $fps")
    fun streamOff() = validate("STREAM OFF")

    // Firmware
    fun otaBegin(sizeBytes: Long, crc32Hex: String) = validate("OTA_BEGIN $sizeBytes $crc32Hex")
}
