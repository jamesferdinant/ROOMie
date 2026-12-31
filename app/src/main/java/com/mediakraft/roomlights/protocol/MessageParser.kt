package com.mediakraft.roomlights.protocol

object MessageParser {
    fun parse(line: String, currentStripLengths: List<Int> = listOf(40, 40, 60, 55)): Msg {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return Msg.Malformed(line)

        val parts = trimmed.split("|")
        val root = parts[0].uppercase()

        return try {
            when (root) {
                "STATE" -> {
                    var bed: BedState? = null
                    var desk: DeskState? = null
                    var version = 3
                    var moodId = 0
                    var moodBed = false
                    var live = "off"
                    var liveBri = 100
                    for (i in 1 until parts.size) {
                        val part = parts[i]
                        if (part.startsWith("LIVEBRI=")) {
                            liveBri = part.substring(8).toIntOrNull() ?: 100
                        } else if (part.startsWith("LIVE=")) {
                            live = part.substring(5).lowercase()
                        } else if (part.startsWith("MOOD=")) {
                            moodId = part.substring(5).toInt()
                        } else if (part.startsWith("MOODBED=")) {
                            moodBed = part.substring(8) == "1"
                        } else if (part.startsWith("BED=")) {
                            val vals = part.substring(4).split(",")
                            if (vals.size >= 7) {
                                bed = BedState(
                                    on = vals[0] == "1",
                                    color = Rgb(vals[1].toInt(), vals[2].toInt(), vals[3].toInt()),
                                    brightness = vals[4].toInt(),
                                    fadeMs = vals[5].toInt(),
                                    level = vals[6].toInt()
                                )
                            }
                        } else if (part.startsWith("DESK=")) {
                            val vals = part.substring(5).split(",")
                            if (vals.size >= 8) {
                                desk = DeskState(
                                    on = vals[0] == "1",
                                    color = Rgb(vals[1].toInt(), vals[2].toInt(), vals[3].toInt()),
                                    brightness = vals[4].toInt(),
                                    effectId = vals[5].toInt(),
                                    speed = vals[6].toInt(),
                                    intensity = vals[7].toInt()
                                )
                            }
                        } else if (part.startsWith("VERSION=")) {
                            version = part.substring(8).toInt()
                        }
                    }
                    if (bed != null && desk != null) {
                        Msg.State(LightState(bed, desk, version, moodId, moodBed, live, liveBri))
                    } else {
                        Msg.Malformed(line)
                    }
                }
                "CONFIG" -> {
                    var len = listOf<Int>()
                    var rev = listOf<Boolean>()
                    var max = 150
                    var pin: List<Int>? = null
                    var zone: List<Zone?>? = null
                    var color = listOf<Rgb?>()
                    var fx = listOf<StripFx?>()
                    var bright = listOf<Int>()
                    for (i in 1 until parts.size) {
                        val part = parts[i]
                        if (part.startsWith("BRI=")) {
                            bright = part.substring(4).split(",").map { it.toInt() }
                        } else if (part.startsWith("LEN=")) {
                            len = part.substring(4).split(",").map { it.toInt() }
                        } else if (part.startsWith("REV=")) {
                            rev = part.substring(4).split(",").map { it == "1" }
                        } else if (part.startsWith("MAX=")) {
                            max = part.substring(4).toInt()
                        } else if (part.startsWith("PIN=")) {
                            pin = part.substring(4).split(",").map { it.toInt() }
                        } else if (part.startsWith("COL=")) {
                            color = part.substring(4).split(",").map { hex ->
                                hex.takeIf { it.length == 6 }?.toIntOrNull(16)?.let { Rgb((it shr 16) and 0xFF, (it shr 8) and 0xFF, it and 0xFF) }
                            }
                        } else if (part.startsWith("FX=")) {
                            fx = part.substring(3).split(",").map { item ->
                                val v = item.split(":").mapNotNull { it.toIntOrNull() }
                                if (v.size == 3) StripFx(v[0], v[1], v[2]) else null
                            }
                        } else if (part.startsWith("ZONE=")) {
                            zone = part.substring(5).split(",").map {
                                when (it) {
                                    "B" -> Zone.BED
                                    "D" -> Zone.DESK
                                    else -> null
                                }
                            }
                        }
                    }
                    // firmware 3.0 sends neither PIN nor ZONE: its four strips are fixed
                    if (pin != null && zone != null) Msg.Config(StripConfig(len, rev, max, pin, zone, color, fx, bright))
                    else Msg.Config(StripConfig(len, rev, max))
                }
                "INFO" -> {
                    var fw = "3.0.0"
                    var proto = 3
                    var ota = true
                    var maxStrip = 150
                    var cpresets = 8
                    for (i in 1 until parts.size) {
                        val part = parts[i]
                        val kv = part.split("=")
                        if (kv.size == 2) {
                            when (kv[0].uppercase()) {
                                "FW" -> fw = kv[1]
                                "PROTO" -> proto = kv[1].toInt()
                                "OTA" -> ota = kv[1] == "1"
                                "MAXSTRIP" -> maxStrip = kv[1].toInt()
                                "CPRESETS" -> cpresets = kv[1].toInt()
                            }
                        }
                    }
                    Msg.Info(DeviceInfo(fw, proto, ota, maxStrip, cpresets))
                }
                "STATUS" -> {
                    var uptime = 0L
                    var heap = 0L
                    var minHeap = 0L
                    var reset = "POWERON"
                    var saves = 0
                    var dropped = 0
                    var conn = 1
                    for (i in 1 until parts.size) {
                        val part = parts[i]
                        val kv = part.split("=")
                        if (kv.size == 2) {
                            when (kv[0].uppercase()) {
                                "UPTIME" -> uptime = kv[1].toLong()
                                "HEAP" -> heap = kv[1].toLong()
                                "MINHEAP" -> minHeap = kv[1].toLong()
                                "RESET" -> reset = kv[1]
                                "SAVES" -> saves = kv[1].toInt()
                                "DROPPED" -> dropped = kv[1].toInt()
                                "CONN" -> conn = kv[1].toInt()
                            }
                        }
                    }
                    Msg.Status(DeviceStatus(uptime, heap, minHeap, reset, saves, dropped, conn))
                }
                "FRAME" -> {
                    if (parts.size >= 3) {
                        val seq = parts[1].toInt()
                        val base64 = parts[2]
                        val decodedFrame = FrameDecoder.decode(seq, base64, currentStripLengths)
                        if (decodedFrame != null) {
                            Msg.Frame(decodedFrame)
                        } else {
                            Msg.Malformed(line)
                        }
                    } else {
                        Msg.Malformed(line)
                    }
                }
                "CPRESET" -> {
                    if (parts.size >= 9) {
                        val slot = parts[1].toInt()
                        val name = parts[2]
                        val effectId = parts[3].toInt()
                        val r = parts[4].toInt()
                        val g = parts[5].toInt()
                        val b = parts[6].toInt()
                        val bright = parts[7].toInt()
                        val speed = parts[8].toInt()
                        val intensity = if (parts.size >= 10) parts[9].toInt() else 50
                        Msg.CPreset(CustomPreset(slot, name, effectId, Rgb(r, g, b), bright, speed, intensity))
                    } else {
                        Msg.Malformed(line)
                    }
                }
                "CPRESET_EMPTY" -> {
                    if (parts.size >= 2) {
                        Msg.CPresetEmpty(parts[1].toInt())
                    } else {
                        Msg.Malformed(line)
                    }
                }
                "CPRESET_END" -> Msg.CPresetEnd
                "EFFECTS" -> {
                    val map = mutableMapOf<Int, String>()
                    if (parts.size > 1) {
                        for (i in 1 until parts.size) {
                            val pair = parts[i].split("=")
                            if (pair.size == 2) {
                                map[pair[0].toInt()] = pair[1]
                            }
                        }
                    } else if (parts.size == 1 && parts[0].contains("=")) {
                        // support comma or equals format
                        val items = trimmed.substring(8).split(",")
                        for (item in items) {
                            val pair = item.split("=")
                            if (pair.size == 2) {
                                map[pair[0].trim().toInt()] = pair[1].trim()
                            }
                        }
                    }
                    Msg.Effects(map)
                }
                "PRESETS" -> {
                    val list = mutableListOf<String>()
                    if (parts.size > 1) {
                        for (i in 1 until parts.size) {
                            list.add(parts[i])
                        }
                    } else if (trimmed.length > 8) {
                        list.addAll(trimmed.substring(8).split(",").map { it.trim() })
                    }
                    Msg.Presets(list)
                }
                "HELP" -> {
                    val text = if (parts.size > 1) parts.drop(1).joinToString("|") else trimmed.substring(5)
                    Msg.Help(text)
                }
                "HELP_END" -> Msg.HelpEnd
                "ACK" -> {
                    val cmd = if (parts.size > 1) parts[1] else trimmed.substring(4)
                    Msg.Ack(cmd.trim())
                }
                "PONG" -> Msg.Pong
                "ERROR" -> {
                    if (parts.size >= 3) {
                        Msg.Error(parts[1], parts[2])
                    } else {
                        Msg.Malformed(line)
                    }
                }
                // MOODSET|id|effect|brightness|speed|saturation|RRGGBB,RRGGBB,...
                "MOODSET" -> {
                    val colors = parts.getOrNull(6)?.split(",")?.map { it.toInt(16) and 0xFFFFFF }.orEmpty()
                    if (parts.size >= 7 && colors.isNotEmpty()) {
                        Msg.MoodSet(
                            id = parts[1].toInt(),
                            effect = parts[2].lowercase(),
                            brightness = parts[3].toInt().coerceIn(0, 100),
                            speed = parts[4].toInt().coerceIn(0, 100),
                            saturation = parts[5].toInt().coerceIn(0, 100),
                            colors = colors
                        )
                    } else {
                        Msg.Malformed(line)
                    }
                }
                // SYNC|mode=smart|area=full|lock=60|speed=50
                "SYNC" -> {
                    val kv = parts.drop(1).mapNotNull { p -> p.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
                    Msg.Sync(
                        SyncSettings(
                            mode = kv["mode"] ?: "smart",
                            area = kv["area"] ?: "full",
                            lock = kv["lock"]?.toIntOrNull()?.coerceIn(30, 100) ?: 60,
                            speed = kv["speed"]?.toIntOrNull()?.coerceIn(0, 100) ?: 50
                        )
                    )
                }
                // WIFI|state|name as hex|ip|rssi|hostname
                "WIFI" -> {
                    if (parts.size >= 5) {
                        val hex = parts[2]
                        val ssid = String(ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, Charsets.UTF_8)
                        Msg.Wifi(WifiInfo(parts[1].uppercase(), ssid, parts[3], parts[4].toIntOrNull() ?: 0, parts.getOrElse(5) { "roomie" }))
                    } else {
                        Msg.Malformed(line)
                    }
                }
                "OTA" -> {
                    if (parts.size >= 3) {
                        Msg.Ota(parts[1], parts[2])
                    } else {
                        Msg.Malformed(line)
                    }
                }
                else -> Msg.Unknown(line)
            }
        } catch (e: Exception) {
            Msg.Malformed(line)
        }
    }
}
