package com.mediakraft.roomlights.bluetooth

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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * The light over the home Wi-Fi (firmware 5.0+): the same text lines as Bluetooth, on TCP 4211.
 */
class TcpTransport(private val host: String, private val network: android.net.Network? = null) : Transport {
    companion object {
        const val TCP_PORT = 4211
        const val UDP_PORT = 4210
        private const val CONNECT_TIMEOUT_MS = 5000   // weak Wi-Fi at the light: replies can take 300 ms+
        private const val MAX_LINE = 8192

        /**
         * Asks the home network who the light is ("RMDISC", answered with "RMHERE|..." by the light).
         * Returns its address, or null when nothing answered within [timeoutMs].
         */
        fun discover(timeoutMs: Int = 3000, network: android.net.Network? = null): String? = try {
            DatagramSocket().use { s ->
                // on the Wi-Fi itself, even when Android sends everything else over mobile data
                if (network != null) try { network.bindSocket(s) } catch (_: Exception) {}
                s.broadcast = true
                s.soTimeout = 100
                val ask = "RMDISC".toByteArray()
                fun ping(addr: String) {
                    try { s.send(DatagramPacket(ask, ask.size, InetAddress.getByName(addr), UDP_PORT)) } catch (_: IOException) {}
                }
                ping("255.255.255.255")
                for (b in directedBroadcasts()) ping(b)   // e.g. 172.16.255.255: passes where 255.255.255.255 does not
                // some routers do not pass broadcasts: also ask every address of the phone's network, one by one,
                // while listening (the sweep ends as soon as the light answers)
                val sweep = Thread { for (addr in subnetAddresses()) { if (s.isClosed) break; ping(addr) } }
                sweep.isDaemon = true
                sweep.start()
                val buf = ByteArray(256)
                val reply = DatagramPacket(buf, buf.size)
                val end = System.currentTimeMillis() + timeoutMs + SWEEP_MS
                var found: String? = null
                while (found == null && System.currentTimeMillis() < end && (sweep.isAlive || System.currentTimeMillis() < end - SWEEP_MS)) {
                    try {
                        reply.length = buf.size
                        s.receive(reply)
                        if (String(reply.data, 0, reply.length).startsWith("RMHERE|")) found = reply.address.hostAddress
                    } catch (_: SocketTimeoutException) {}
                }
                found
            }
        } catch (e: IOException) {
            null
        }

        private const val SWEEP_MS = 6000

        /** The broadcast address of each Wi-Fi network the phone is on (the whole network, not just the swept /20). */
        private fun directedBroadcasts(): List<String> {
            val out = ArrayList<String>()
            try {
                for (nif in java.net.NetworkInterface.getNetworkInterfaces()) {
                    if (!nif.isUp || nif.isLoopback || !nif.name.startsWith("wlan")) continue
                    for (ia in nif.interfaceAddresses) {
                        if (ia.address !is java.net.Inet4Address) continue
                        ia.broadcast?.hostAddress?.let { out.add(it) }
                    }
                }
            } catch (_: Exception) {}
            return out
        }

        /** The other host addresses of the Wi-Fi network the phone is on (at most a /20). */
        private fun subnetAddresses(): List<String> {
            val out = ArrayList<String>()
            try {
                for (nif in java.net.NetworkInterface.getNetworkInterfaces()) {
                    if (!nif.isUp || nif.isLoopback || !nif.name.startsWith("wlan")) continue
                    for (ia in nif.interfaceAddresses) {
                        val a = ia.address as? java.net.Inet4Address ?: continue
                        val prefix = maxOf(ia.networkPrefixLength.toInt(), 20)
                        val ip = a.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                        val net = ip and (-1 shl (32 - prefix))
                        val count = (1 shl (32 - prefix)) - 1
                        for (i in 1 until count) {
                            val h = net or i
                            if (h != ip) out.add("${h ushr 24}.${(h shr 16) and 255}.${(h shr 8) and 255}.${h and 255}")
                        }
                    }
                }
            } catch (_: Exception) {}
            return out
        }    }

    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected)
    override val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 256)
    override val lines: Flow<String> = _lines.asSharedFlow()

    private val _info = MutableStateFlow(TransportInfo(kind = "Wi-Fi", deviceName = "roomie", deviceMac = host))
    override val info: StateFlow<TransportInfo> = _info.asStateFlow()

    override var logger: ((String) -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private class Link(val socket: Socket) {
        val outgoing = Channel<ByteArray>(Channel.BUFFERED)
    }

    @Volatile private var link: Link? = null
    @Volatile private var closed = false

    private fun log(msg: String) {
        logger?.invoke(msg)
    }

    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        dropLink()
        _state.value = ConnState.Connecting()
        try {
            log("trying Wi-Fi $host:$TCP_PORT…")
            val socket = network?.socketFactory?.createSocket() ?: Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, TCP_PORT), CONNECT_TIMEOUT_MS)
            val newLink = Link(socket)
            link = newLink
            startReader(newLink)
            startWriter(newLink)
            log("connected over Wi-Fi to $host")
            _state.value = ConnState.Connected
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("✗ Wi-Fi $host: ${e.javaClass.simpleName}: ${e.message}")
            if (!closed) _state.value = ConnState.Reconnecting(lastError = "Wi-Fi: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun startReader(l: Link) {
        scope.launch {
            try {
                val input = BufferedInputStream(l.socket.getInputStream())
                val buffer = ByteArray(2048)
                val line = ByteArrayOutputStream()
                while (isActive) {
                    val count = input.read(buffer)
                    if (count < 0) throw IOException("closed by the light")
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

    private fun startWriter(l: Link) {
        scope.launch {
            try {
                val output = l.socket.getOutputStream()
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
        if (link !== l || closed) return
        log("✗ Wi-Fi connection lost: $reason")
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
        try {
            l.socket.close()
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
