package com.mediakraft.roomlights.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

class SppTransport(
    context: Context,
    private val savedMac: String?,
    private val onDeviceResolved: (mac: String, name: String) -> Unit = { _, _ -> }
) : Transport {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val DEVICE_NAME = "RoomLights-ESP32"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val MAX_LINE = 4096

        fun hasConnectPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private val appContext = context.applicationContext

    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected)
    override val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 256)
    override val lines: Flow<String> = _lines.asSharedFlow()

    private val _info = MutableStateFlow(TransportInfo(kind = "Bluetooth", deviceMac = savedMac))
    override val info: StateFlow<TransportInfo> = _info.asStateFlow()

    override var logger: ((String) -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private class Link(val socket: BluetoothSocket) {
        val outgoing = Channel<ByteArray>(Channel.BUFFERED)
    }

    @Volatile private var link: Link? = null
    @Volatile private var closed = false

    private fun log(msg: String) {
        logger?.invoke(msg)
    }

    private fun fail(reason: ConnError, detail: String) {
        log("✗ $reason: $detail")
        _state.value = ConnState.Error(reason, detail)
    }

    @SuppressLint("MissingPermission")
    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        dropLink()
        _state.value = ConnState.Connecting()

        // 1. Permission
        val granted = hasConnectPermission(appContext)
        _info.value = _info.value.copy(permissionGranted = granted)
        if (!granted) {
            fail(ConnError.NO_PERMISSION, "Nearby devices permission is not granted.")
            return@withContext
        }

        try {
            // 2. Adapter
            val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            val adapterOn = adapter?.isEnabled == true
            _info.value = _info.value.copy(adapterOn = adapterOn)
            if (adapter == null) {
                fail(ConnError.BT_OFF, "This device has no Bluetooth adapter.")
                return@withContext
            }
            if (!adapterOn) {
                fail(ConnError.BT_OFF, "Bluetooth is turned off.")
                return@withContext
            }

            // 3. Device: saved MAC first, else the bonded device with the expected name
            val bonded = adapter.bondedDevices.orEmpty()
            val device = bonded.firstOrNull { savedMac != null && it.address.equals(savedMac, ignoreCase = true) }
                ?: bonded.firstOrNull { it.name == DEVICE_NAME }
            if (device == null) {
                fail(
                    ConnError.NOT_PAIRED,
                    "\"$DEVICE_NAME\" is not paired with this phone (${bonded.size} paired devices found)."
                )
                return@withContext
            }
            val name = device.name ?: DEVICE_NAME
            _info.value = _info.value.copy(deviceName = name, deviceMac = device.address)
            log("device: $name ${device.address}")

            // 4. Discovery slows down and can break RFCOMM connects
            try {
                adapter.cancelDiscovery()
            } catch (e: SecurityException) {
                log("cancelDiscovery skipped: ${e.message}")
            }

            // 5. Three ways to open the socket, 10 s each
            val attempts = listOf<Pair<String, () -> BluetoothSocket>>(
                "secure RFCOMM" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
                "insecure RFCOMM" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
                "RFCOMM channel 1 (reflection)" to {
                    device.javaClass.getMethod("createRfcommSocket", Int::class.java)
                        .invoke(device, 1) as BluetoothSocket
                }
            )
            var socket: BluetoothSocket? = null
            var timeouts = 0
            var lastFailure = ""
            for ((label, factory) in attempts) {
                if (closed) return@withContext
                when (val result = openSocket(label, factory)) {
                    is OpenResult.Ok -> {
                        socket = result.socket
                        _info.value = _info.value.copy(socketMethod = label)
                        log("socket connected via $label")
                    }
                    is OpenResult.Failed -> {
                        if (result.timedOut) timeouts++
                        lastFailure = result.message
                    }
                }
                if (socket != null) break
            }

            if (socket == null) {
                val hint = "Is the light powered? Is another app (e.g. a Bluetooth terminal) connected to it?"
                val reason = if (timeouts == attempts.size) ConnError.TIMEOUT else ConnError.DEVICE_UNREACHABLE
                fail(reason, "$hint ($lastFailure)")
                if (!closed) _state.value = ConnState.Reconnecting(lastError = "$reason: $lastFailure")
                return@withContext
            }
            if (closed) {
                closeQuietly(socket)
                return@withContext
            }

            // 6. Connected: start reader + writer, the repository then runs the connect sequence
            val newLink = Link(socket)
            link = newLink
            onDeviceResolved(device.address, name)
            startReader(newLink)
            startWriter(newLink)
            _state.value = ConnState.Connected
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            fail(ConnError.NO_PERMISSION, e.message ?: "Bluetooth permission denied.")
        } catch (e: Exception) {
            fail(ConnError.DEVICE_UNREACHABLE, "${e.javaClass.simpleName}: ${e.message}")
            if (!closed) _state.value = ConnState.Reconnecting(lastError = e.message ?: e.javaClass.simpleName)
        }
    }

    private sealed class OpenResult {
        class Ok(val socket: BluetoothSocket) : OpenResult()
        class Failed(val timedOut: Boolean, val message: String) : OpenResult()
    }

    @SuppressLint("MissingPermission")
    private fun openSocket(label: String, factory: () -> BluetoothSocket): OpenResult {
        val socket = try {
            factory()
        } catch (e: Exception) {
            val msg = "$label: could not create socket (${e.javaClass.simpleName}: ${e.message})"
            log("✗ $msg")
            return OpenResult.Failed(false, msg)
        }
        var timedOut = false
        // connect() cannot be cancelled, so a watchdog closes the socket to unblock it
        val watchdog = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            timedOut = true
            closeQuietly(socket)
        }
        return try {
            log("trying $label…")
            socket.connect()
            watchdog.cancel()
            OpenResult.Ok(socket)
        } catch (e: IOException) {
            watchdog.cancel()
            closeQuietly(socket)
            val msg = if (timedOut) "$label: timed out after ${CONNECT_TIMEOUT_MS / 1000} s" else "$label: ${e.message}"
            log("✗ $msg")
            OpenResult.Failed(timedOut, msg)
        }
    }

    // 7. Reader: accumulate bytes, split on '\n', strip '\r'
    private fun startReader(l: Link) {
        scope.launch {
            try {
                val input = BufferedInputStream(l.socket.inputStream)
                val buffer = ByteArray(1024)
                val line = ByteArrayOutputStream()
                while (isActive) {
                    val count = input.read(buffer)
                    if (count < 0) throw IOException("stream closed by the light")
                    for (i in 0 until count) {
                        val b = buffer[i]
                        if (b == '\n'.code.toByte()) {
                            val text = line.toString(Charsets.UTF_8.name()).removeSuffix("\r")
                            line.reset()
                            _lines.emit(text)
                        } else if (line.size() < MAX_LINE) {
                            line.write(b.toInt())
                        }
                    }
                }
            } catch (e: IOException) {
                onLinkLost(l, "read failed: ${e.message}")
            }
        }
    }

    // 8. Writer
    private fun startWriter(l: Link) {
        scope.launch {
            try {
                val output = l.socket.outputStream
                for (bytes in l.outgoing) {
                    output.write(bytes)
                    output.flush()
                }
            } catch (e: IOException) {
                onLinkLost(l, "write failed: ${e.message}")
            }
        }
    }

    private fun onLinkLost(l: Link, reason: String) {
        if (link !== l || closed) return // this link was replaced or closed on purpose
        log("✗ connection lost: $reason")
        dropLink()
        _state.value = ConnState.Reconnecting(lastError = reason)
    }

    override suspend fun sendLine(line: String) = sendBytes("$line\n".toByteArray(Charsets.UTF_8))

    override suspend fun sendBytes(bytes: ByteArray) {
        val l = link ?: throw IOException("not connected")
        l.outgoing.send(bytes)
    }

    private fun dropLink() {
        val l = link ?: return
        link = null
        l.outgoing.close()
        closeQuietly(l.socket)
    }

    private fun closeQuietly(socket: BluetoothSocket) {
        try {
            socket.close()
        } catch (e: IOException) {
            log("socket close: ${e.message}")
        }
    }

    override fun close() {
        closed = true
        dropLink()
        scope.cancel()
        _state.value = ConnState.Disconnected
    }
}
