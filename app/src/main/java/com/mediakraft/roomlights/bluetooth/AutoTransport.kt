package com.mediakraft.roomlights.bluetooth

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The light over Wi-Fi when it is on the home network, else over Bluetooth.
 *
 * The light runs one of the two (both do not fit in its memory): Wi-Fi when it can reach the home
 * network, Bluetooth when it cannot. So every (re)connect looks on the Wi-Fi first (the address it had
 * last time, then a broadcast) and falls back to the paired light over Bluetooth.
 */
class AutoTransport(
    context: Context,
    private val savedMac: String?,
    private val savedIp: String?,
    private val onDeviceResolved: (mac: String, name: String) -> Unit,
    private val onIpFound: (ip: String) -> Unit
) : Transport {
    private val appContext = context.applicationContext

    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected)
    override val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 256)
    override val lines: Flow<String> = _lines.asSharedFlow()

    private val _info = MutableStateFlow(TransportInfo(kind = "Wi-Fi / Bluetooth", deviceMac = savedMac))
    override val info: StateFlow<TransportInfo> = _info.asStateFlow()

    override var logger: ((String) -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var inner: Transport? = null
    private var forward: Job? = null
    @Volatile private var lastIp: String? = savedIp
    @Volatile private var closed = false

    private fun log(msg: String) {
        logger?.invoke(msg)
    }

    /** The light's lines from [t] from now on; its state too once [withState]. */
    private fun follow(t: Transport, withState: Boolean) {
        forward?.cancel()
        forward = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) { t.lines.collect { _lines.emit(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { t.info.collect { _info.value = it } }
            if (withState) launch(start = CoroutineStart.UNDISPATCHED) { t.state.collect { _state.value = it } }
        }
    }

    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        forward?.cancel()
        inner?.close()
        inner = null
        _state.value = ConnState.Connecting()

        // 1. Wi-Fi: the address from last time, then whoever answers the broadcast
        // a VPN on the phone takes the light's Wi-Fi traffic too: straight to Bluetooth
        val vpn = vpnOn()
        val wifi = if (vpn) null else wifiNetwork()
        if (vpn) log("a VPN is on: the light is reached over Bluetooth")
        else if (wifi == null) log("phone is not on Wi-Fi")
        val tried = mutableSetOf<String>()
        for (step in 0..1) {
            if (vpn) break
            val ip = if (step == 0) lastIp else TcpTransport.discover(network = wifi).also { if (it == null) log("no light answered on the Wi-Fi") }
            if (ip == null || !tried.add(ip)) continue
            val tcp = TcpTransport(ip, wifi)
            tcp.logger = logger
            follow(tcp, withState = false)               // its first lines (STATE, CONFIG) must not be missed
            tcp.connect()
            if (tcp.state.value is ConnState.Connected) {
                inner = tcp
                lastIp = ip
                onIpFound(ip)
                follow(tcp, withState = true)
                return@withContext
            }
            forward?.cancel()
            tcp.close()
        }
        if (closed) return@withContext

        // 2. Bluetooth
        val spp = SppTransport(appContext, savedMac, onDeviceResolved)
        spp.logger = logger
        inner = spp
        follow(spp, withState = true)
        spp.connect()
        // the light is on Bluetooth only for a while after power-up: tell it to stay there
        if (vpn && spp.state.value is ConnState.Connected) {
            try { spp.sendLine(com.mediakraft.roomlights.protocol.Cmd.btMode()) } catch (_: Exception) {}
        }
    }

    /** A VPN is up on the phone (it would carry the Wi-Fi traffic to the light, which it cannot reach). */
    private fun vpnOn(): Boolean = try {
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        }
    } catch (_: Exception) {
        false
    }

    /** The phone's Wi-Fi network, so the light is looked for there and not over mobile data. */
    private fun wifiNetwork(): android.net.Network? = try {
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    } catch (_: Exception) {
        null
    }

    override suspend fun sendLine(line: String) {
        (inner ?: throw java.io.IOException("not connected")).sendLine(line)
    }

    override suspend fun sendBytes(bytes: ByteArray) {
        (inner ?: throw java.io.IOException("not connected")).sendBytes(bytes)
    }

    override fun close() {
        closed = true
        forward?.cancel()
        inner?.close()
        inner = null
        scope.cancel()
        _state.value = ConnState.Disconnected
    }
}
