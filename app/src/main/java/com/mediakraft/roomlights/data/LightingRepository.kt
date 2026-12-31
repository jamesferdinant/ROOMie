package com.mediakraft.roomlights.data

import com.mediakraft.roomlights.bluetooth.ConnError
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.Transport
import com.mediakraft.roomlights.bluetooth.TransportInfo
import com.mediakraft.roomlights.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.*
import java.io.IOException

data class LogEntry(
    val timestamp: Long,
    val direction: Direction,
    val text: String,
    val msg: Msg? = null
) {
    enum class Direction { SENT, RECEIVED, INFO }
}

/** Live counters for the connection debug card. */
data class ConnStats(
    val bytesIn: Long = 0,
    val bytesOut: Long = 0,
    val linesIn: Long = 0,
    val linesOut: Long = 0,
    val lastLine: String? = null,
    val lastLineAt: Long? = null,
    val lastStateAt: Long? = null,
    val lastError: String? = null
)

/**
 * Single source of truth for the connection and the light state.
 * Owns the one active [Transport]; the UI reads [connState] and nothing else.
 */
class LightingRepository(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val clock: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val RECONNECT_DELAY_MS = 3000L
        const val NO_REPLY_TIMEOUT_MS = 5000L
        const val HEALTH_INTERVAL_MS = 10_000L
        const val MAX_COMMAND_LENGTH = 63
        private const val MAX_LOG_ENTRIES = 1000

        const val OTA_READY_TIMEOUT_MS = 5000L
        /** Longer than the light's own 10 s data timeout, so its OTA|ERROR|TIMEOUT arrives first. */
        const val OTA_BLOCK_TIMEOUT_MS = 15_000L
        /** The light's Bluetooth receive queue is small: feed it in slices it can always hold. */
        const val OTA_SLICE_BYTES = 256
        const val OTA_SLICE_GAP_MS = 10L
        /** After a failure the light discards leftover bytes until the line has been quiet for 0.5 s. */
        const val OTA_RECOVER_MS = 1500L
        const val OTA_REBOOT_WAIT_MS = 5000L
        const val STRIP_RESTART_WAIT_MS = 2500L
    }

    private class OtaFailure(val code: String) : Exception(code)

    var transport: Transport? = null
        private set

    private val _connState = MutableStateFlow<ConnState>(ConnState.Disconnected)
    val connState: StateFlow<ConnState> = _connState.asStateFlow()

    private val _transportInfo = MutableStateFlow<TransportInfo?>(null)
    val transportInfo: StateFlow<TransportInfo?> = _transportInfo.asStateFlow()

    private val _stats = MutableStateFlow(ConnStats())
    val stats: StateFlow<ConnStats> = _stats.asStateFlow()

    private val _lightState = MutableStateFlow<LightState?>(null)
    val lightState: StateFlow<LightState?> = _lightState.asStateFlow()

    private val _stripConfig = MutableStateFlow(StripConfig(listOf(40, 40, 60, 55), listOf(false, false, false, true), 150))
    val stripConfig: StateFlow<StripConfig> = _stripConfig.asStateFlow()

    private val _sync = MutableStateFlow<SyncSettings?>(null)
    val sync: StateFlow<SyncSettings?> = _sync.asStateFlow()

    private val _wifi = MutableStateFlow<WifiInfo?>(null)
    val wifi: StateFlow<WifiInfo?> = _wifi.asStateFlow()

    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()

    private val _deviceStatus = MutableStateFlow<DeviceStatus?>(null)
    val deviceStatus: StateFlow<DeviceStatus?> = _deviceStatus.asStateFlow()

    private val _currentFrame = MutableStateFlow<LedFrame?>(null)
    val currentFrame: StateFlow<LedFrame?> = _currentFrame.asStateFlow()

    private val _customPresets = MutableStateFlow<Map<Int, CustomPreset>>(emptyMap())
    val customPresets: StateFlow<Map<Int, CustomPreset>> = _customPresets.asStateFlow()

    private val _helpLines = MutableStateFlow<List<String>>(emptyList())
    val helpLines: StateFlow<List<String>> = _helpLines.asStateFlow()

    private val _logEntries = MutableStateFlow<List<LogEntry>>(emptyList())
    val logEntries: StateFlow<List<LogEntry>> = _logEntries.asStateFlow()

    private val _firmwareUpdate = MutableStateFlow<FirmwareUpdate>(FirmwareUpdate.Idle)
    val firmwareUpdate: StateFlow<FirmwareUpdate> = _firmwareUpdate.asStateFlow()

    /** Every parsed message, in arrival order. Used for confirmations and the self-test. */
    private val _incoming = MutableSharedFlow<Msg>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val incoming: SharedFlow<Msg> = _incoming.asSharedFlow()

    /** Short texts for the snackbar ("Not connected to the light", …). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** FRAME lines arrive 12 times a second; they are only kept in the console log when this is on. */
    @Volatile var logFrames: Boolean = false

    private val lock = Any()
    private var transportJob: Job? = null
    private var sessionJob: Job? = null
    private var reconnectJob: Job? = null
    private var otaJob: Job? = null
    private var attempt = 1
    @Volatile private var streamWanted = true
    @Volatile private var streamFps = 12

    // ---- transport ownership ----

    /**
     * Makes [newTransport] the only active transport: stops the old one's collectors, closes it,
     * starts collecting the new one's state and lines, then connects. Pass null to disconnect.
     */
    fun setTransport(newTransport: Transport?) {
        synchronized(lock) {
            transportJob?.cancel()
            sessionJob?.cancel()
            reconnectJob?.cancel()
            otaJob?.cancel()
            transport?.close()

            transport = newTransport
            attempt = 1
            _stats.value = ConnStats()
            _transportInfo.value = newTransport?.info?.value
            _currentFrame.value = null
            if (newTransport == null) {
                transition(ConnState.Disconnected)
                return
            }
            newTransport.logger = { logInfo(it) }
            logInfo("transport: ${newTransport.info.value.kind}")
        }
        val t = newTransport ?: return
        // UNDISPATCHED: the collectors are subscribed before connect() can emit anything
        transportJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) { t.lines.collect { onLine(t, it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { t.info.collect { if (transport === t) _transportInfo.value = it } }
            launch(start = CoroutineStart.UNDISPATCHED) { t.state.collect { onTransportState(t, it) } }
            t.connect()
        }
    }

    private fun onTransportState(t: Transport, s: ConnState): Unit = synchronized(lock) {
        if (transport !== t) return
        when (s) {
            is ConnState.Connecting -> {
                sessionJob?.cancel()
                transition(ConnState.Connecting(attempt))
            }
            is ConnState.Connected -> {
                attempt = 1
                transition(ConnState.Connected)
                startSession(t, watchForReply = true)
            }
            is ConnState.Demo -> {
                attempt = 1
                transition(ConnState.Demo)
                startSession(t, watchForReply = false)
            }
            is ConnState.Reconnecting -> {
                sessionJob?.cancel()
                noteError(s.lastError)
                transition(ConnState.Reconnecting(attempt, s.lastError))
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    delay(RECONNECT_DELAY_MS)
                    synchronized(lock) { attempt++ }
                    t.connect()
                }
            }
            is ConnState.Error -> {
                sessionJob?.cancel()
                noteError("${s.reason}: ${s.detail}")
                transition(s)
            }
            is ConnState.Disconnected -> {
                sessionJob?.cancel()
                transition(ConnState.Disconnected)
            }
            else -> transition(s)
        }
    }

    /** Connect sequence, then the no-reply watchdog, then the periodic health check. */
    private fun startSession(t: Transport, watchForReply: Boolean) {
        sessionJob?.cancel()
        sessionJob = scope.launch {
            write(t, Cmd.getInfo())
            write(t, Cmd.getConfig())
            write(t, Cmd.getState())
            if (streamWanted) write(t, Cmd.streamOn(streamFps))

            if (watchForReply) {
                while (true) {
                    delay(NO_REPLY_TIMEOUT_MS)
                    val waiting = synchronized(lock) {
                        val cur = _connState.value
                        val silent = cur is ConnState.Connected || (cur is ConnState.Error && cur.reason == ConnError.NO_REPLY)
                        if (silent && cur is ConnState.Connected) {
                            val detail = "Connected, but the light has not answered GET_STATE for ${NO_REPLY_TIMEOUT_MS / 1000} s."
                            noteError("NO_REPLY: $detail")
                            transition(ConnState.Error(ConnError.NO_REPLY, detail))
                        }
                        silent
                    }
                    if (!waiting) break
                    write(t, Cmd.getState()) // socket stays open, keep asking
                }
            }

            while (true) {
                delay(HEALTH_INTERVAL_MS)
                write(t, Cmd.status())
            }
        }
    }

    /** Logs every transition with a timestamp. Must be called with [lock] held. */
    private fun transition(new: ConnState) {
        val old = _connState.value
        if (old == new) return
        _connState.value = new
        logInfo("state: $old → $new")
    }

    private fun noteError(text: String) {
        _stats.update { it.copy(lastError = text) }
    }

    // ---- sending ----

    /**
     * Sends one command line. Returns false (with a console entry and a snackbar message)
     * when it could not be sent; nothing is ever dropped silently.
     */
    suspend fun send(cmd: String): Boolean {
        val line = cmd.trim()
        if (line.isEmpty()) return false
        val longOk = line.startsWith("WIFI_SET ", ignoreCase = true) && line.length <= 205
        if (line.length > MAX_COMMAND_LENGTH && !longOk) {
            logInfo("✗ not sent (longer than $MAX_COMMAND_LENGTH characters): $line")
            _messages.tryEmit("Command too long (max $MAX_COMMAND_LENGTH characters)")
            return false
        }
        val t = transport
        if (t == null || !_connState.value.canSend) {
            logInfo("✗ not sent: $line")
            _messages.tryEmit("Not connected to the light")
            return false
        }
        if (_connState.value is ConnState.Updating) {
            logInfo("✗ not sent (firmware update running): $line")
            _messages.tryEmit("Firmware update in progress")
            return false
        }
        if (line.equals("HELP", ignoreCase = true)) _helpLines.value = emptyList()
        return write(t, line)
    }

    /** While the light is receiving a firmware image every byte is image data: only the updater may write. */
    private suspend fun write(t: Transport, line: String, fromUpdater: Boolean = false): Boolean {
        if (!fromUpdater && _connState.value is ConnState.Updating) return false
        // logged before it is written; the Wi-Fi password never goes into the log
        addLog(LogEntry.Direction.SENT, if (line.startsWith("WIFI_SET ", true)) "WIFI_SET (name + password hidden)" else line)
        return try {
            t.sendLine(line)
            _stats.update { it.copy(bytesOut = it.bytesOut + line.length + 1, linesOut = it.linesOut + 1) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logInfo("✗ write failed for \"$line\": ${e.javaClass.simpleName}: ${e.message}")
            noteError("write failed: ${e.message}")
            false
        }
    }

    /** Live FRAMEs are only needed while a preview is visible. */
    fun setStreaming(enabled: Boolean, fps: Int = 12) {
        streamWanted = enabled
        streamFps = fps
        val t = transport ?: return
        if (!_connState.value.canSend) return // during an update write() drops it; the session restores it afterwards
        scope.launch { write(t, if (enabled) Cmd.streamOn(fps) else Cmd.streamOff()) }
    }

    /** Puts live FRAMEs back to what the visible screen asked for (the self-test turns them off). */
    fun resumeStreaming() = setStreaming(streamWanted, streamFps)

    // ---- firmware update ----

    /**
     * Sends [image] (a compiled ESP32 .bin) to the light: OTA_BEGIN, then the raw bytes one block
     * at a time, each confirmed by the light before the next. Progress and the result are in
     * [firmwareUpdate]. Runs in the repository's scope, so leaving the screen does not stop it.
     * Returns false when it could not be started.
     */
    fun startFirmwareUpdate(image: ByteArray): Boolean = synchronized(lock) {
        val t = transport
        val cur = _connState.value
        if (t == null || !(cur is ConnState.Synced || cur is ConnState.Demo)) {
            _messages.tryEmit("Not connected to the light")
            return false
        }
        val session = sessionJob
        transition(ConnState.Updating)
        _firmwareUpdate.value = FirmwareUpdate.Running(0, image.size)
        otaJob = scope.launch { runFirmwareUpdate(t, image, resume = cur, session = session) }
        true
    }

    private suspend fun runFirmwareUpdate(t: Transport, image: ByteArray, resume: ConnState, session: Job?) {
        val result = try {
            session?.cancelAndJoin() // no STATUS or GET_STATE line may land in the middle of the image
            coroutineScope {
                val replies = Channel<Msg>(Channel.UNLIMITED)
                // UNDISPATCHED: listening before OTA_BEGIN is written
                val listeners = launch(start = CoroutineStart.UNDISPATCHED) {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        incoming.collect { if (it is Msg.Ota || it is Msg.Error) replies.trySend(it) }
                    }
                    connState.first { it !is ConnState.Updating }
                    replies.trySend(Msg.Ota("ERROR", "CONNECTION_LOST"))
                }
                try {
                    transferFirmware(t, image, replies)
                } finally {
                    listeners.cancel()
                }
            }
        } catch (e: CancellationException) {
            _firmwareUpdate.value = FirmwareUpdate.Failed("INTERRUPTED")
            throw e
        }
        _firmwareUpdate.value = result
        logInfo(if (result is FirmwareUpdate.Failed) "✗ firmware update failed: ${result.code}" else "firmware update done, the light restarts")

        if (result is FirmwareUpdate.Done && resume !is ConnState.Demo) {
            // the light reboots now; if the phone does not notice the dead link by itself, reconnect
            val noticed = withTimeoutOrNull(OTA_REBOOT_WAIT_MS) { connState.first { it !is ConnState.Updating } }
            if (noticed == null && transport === t) t.connect()
            return
        }
        if (result is FirmwareUpdate.Failed) delay(OTA_RECOVER_MS)
        synchronized(lock) {
            if (transport !== t || _connState.value !is ConnState.Updating) return
            transition(if (resume is ConnState.Demo) ConnState.Demo else ConnState.Connected)
            startSession(t, watchForReply = resume !is ConnState.Demo)
        }
    }

    private suspend fun transferFirmware(t: Transport, image: ByteArray, replies: ReceiveChannel<Msg>): FirmwareUpdate {
        /** The detail of the next OTA|[type] reply that [accept]s; throws what came instead. */
        suspend fun await(type: String, timeoutMs: Long, accept: (String) -> Boolean = { true }): String =
            withTimeoutOrNull(timeoutMs) {
                var detail: String? = null
                while (detail == null) {
                    when (val msg = replies.receive()) {
                        is Msg.Ota -> when {
                            msg.type == "ERROR" -> throw OtaFailure(msg.detail)
                            msg.type == type && accept(msg.detail) -> detail = msg.detail
                        }
                        is Msg.Error -> if (msg.command.startsWith("OTA_BEGIN", ignoreCase = true)) throw OtaFailure(msg.code)
                        else -> {}
                    }
                }
                detail
            } ?: throw OtaFailure("NO_REPLY")

        return try {
            val begin = Cmd.otaBegin(image.size.toLong(), Crc32.compute(image))
            if (!write(t, begin, fromUpdater = true)) throw OtaFailure("CONNECTION_LOST")
            val block = await("READY", OTA_READY_TIMEOUT_MS).toIntOrNull()?.takeIf { it > 0 } ?: throw OtaFailure("BAD_REPLY")
            logInfo("firmware update: ${image.size} bytes, blocks of $block")

            var sent = 0
            while (sent < image.size) {
                val blockEnd = minOf(sent + block, image.size)
                while (sent < blockEnd) {
                    val sliceEnd = minOf(sent + OTA_SLICE_BYTES, blockEnd)
                    val count = sliceEnd - sent
                    t.sendBytes(image.copyOfRange(sent, sliceEnd))
                    _stats.update { it.copy(bytesOut = it.bytesOut + count) }
                    sent = sliceEnd
                    delay(OTA_SLICE_GAP_MS)
                }
                // the light answers OTA|PROG|<total received> after writing each block to flash
                await("PROG", OTA_BLOCK_TIMEOUT_MS) { (it.toIntOrNull() ?: -1) >= blockEnd }
                _firmwareUpdate.value = FirmwareUpdate.Running(blockEnd, image.size)
            }
            await("OK", OTA_BLOCK_TIMEOUT_MS)
            FirmwareUpdate.Done
        } catch (e: OtaFailure) {
            FirmwareUpdate.Failed(e.code)
        } catch (e: IOException) {
            FirmwareUpdate.Failed("CONNECTION_LOST")
        }
    }

    // ---- receiving ----

    private fun onLine(t: Transport, line: String) {
        if (transport !== t) return
        val now = clock()
        val isFrame = line.startsWith("FRAME|") || line.startsWith("OTA|PROG|") // high-volume lines
        _stats.update {
            it.copy(
                bytesIn = it.bytesIn + line.length + 1,
                linesIn = it.linesIn + 1,
                lastLine = if (line.length > 80) line.take(80) + "…" else line,
                lastLineAt = now
            )
        }
        if (!isFrame || logFrames) addLog(LogEntry.Direction.RECEIVED, line) // logged before it is parsed

        val msg = MessageParser.parse(line, _stripConfig.value.len)
        when (msg) {
            is Msg.State -> {
                _lightState.value = msg.state
                _stats.update { it.copy(lastStateAt = now) }
                synchronized(lock) {
                    val cur = _connState.value
                    if (transport === t && (cur is ConnState.Connected || (cur is ConnState.Error && cur.reason == ConnError.NO_REPLY))) {
                        transition(ConnState.Synced)
                    }
                }
            }
            is Msg.Config -> {
                val c = msg.config
                val n = c.len.size
                if (n >= 4 && c.rev.size == n && c.pin.size == n && c.zone.size == n) _stripConfig.value = c
            }
            is Msg.Ack -> if (listOf("STRIP_ADD ", "STRIP_DEL ", "STRIP_PIN ").any { msg.command.startsWith(it, true) }) {
                reconnectAfterRestart(t)
            }
            is Msg.Info -> _deviceInfo.value = msg.info
            is Msg.Wifi -> _wifi.value = msg.wifi
            is Msg.Sync -> _sync.value = msg.sync
            is Msg.Status -> _deviceStatus.value = msg.status
            is Msg.Frame -> _currentFrame.value = msg.frame
            is Msg.CPreset -> _customPresets.update { it + (msg.preset.slot to msg.preset) }
            is Msg.CPresetEmpty -> _customPresets.update { it - msg.slot }
            is Msg.Help -> _helpLines.update { it + msg.text }
            is Msg.Error -> _messages.tryEmit("Light rejected \"${msg.command}\" (${msg.code})")
            is Msg.Malformed -> if (!isFrame) logInfo("✗ could not parse: $line")
            else -> {}
        }
        _incoming.tryEmit(msg)
    }

    /**
     * The light restarts after adding or removing a strip. The phone can take a long time to
     * notice a link that died without a goodbye, so reconnect when it has not noticed by itself.
     */
    private fun reconnectAfterRestart(t: Transport) {
        scope.launch {
            delay(STRIP_RESTART_WAIT_MS)
            if (transport === t && t.state.value is ConnState.Connected) {
                logInfo("the light restarted with the new strip setup, reconnecting")
                t.connect()
            }
        }
    }

    // ---- console log ----

    fun logInfo(text: String) = addLog(LogEntry.Direction.INFO, text)

    /** Optional mirror of the console log (logcat on the device). */
    @Volatile var logSink: ((LogEntry) -> Unit)? = null

    private fun addLog(direction: LogEntry.Direction, text: String) {
        val entry = LogEntry(clock(), direction, text)
        logSink?.invoke(entry)
        _logEntries.update { current ->
            if (current.size >= MAX_LOG_ENTRIES) current.drop(current.size - MAX_LOG_ENTRIES + 1) + entry else current + entry
        }
    }

    fun clearLogs() {
        _logEntries.value = emptyList()
    }
}
