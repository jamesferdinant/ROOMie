package com.mediakraft.roomlights.bluetooth

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class ConnError {
    NO_PERMISSION, BT_OFF, NOT_PAIRED, DEVICE_UNREACHABLE, TIMEOUT, NO_REPLY
}

sealed class ConnState {
    object Disconnected : ConnState()
    data class Connecting(val attempt: Int = 1) : ConnState()
    object Connected : ConnState()
    object Synced : ConnState()
    data class Reconnecting(val attempt: Int = 1, val lastError: String = "") : ConnState()
    object Demo : ConnState()
    object Updating : ConnState()
    data class Error(val reason: ConnError, val detail: String) : ConnState()

    /** True when a command can actually be written to the light (or the simulator). */
    val canSend: Boolean
        get() = this is Connected || this is Synced || this is Demo || this is Updating ||
            (this is Error && reason == ConnError.NO_REPLY)

    override fun toString(): String = when (this) {
        is Disconnected -> "Disconnected"
        is Connecting -> "Connecting(attempt=$attempt)"
        is Connected -> "Connected"
        is Synced -> "Synced"
        is Reconnecting -> "Reconnecting(attempt=$attempt, lastError=$lastError)"
        is Demo -> "Demo"
        is Updating -> "Updating"
        is Error -> "Error($reason, $detail)"
    }
}

/** Static facts about the active transport, shown on the connection debug card. */
data class TransportInfo(
    val kind: String,
    val permissionGranted: Boolean? = null,
    val adapterOn: Boolean? = null,
    val deviceName: String? = null,
    val deviceMac: String? = null,
    val socketMethod: String? = null
)

interface Transport {
    val state: StateFlow<ConnState>
    val lines: Flow<String>
    val info: StateFlow<TransportInfo>

    /** Receives one human readable line per notable event. Set by the repository before connect(). */
    var logger: ((String) -> Unit)?

    /** May be called again after the state went to Reconnecting. Never throws: failures end up in [state]. */
    suspend fun connect()
    suspend fun sendLine(line: String)
    suspend fun sendBytes(bytes: ByteArray)
    fun close()
}
