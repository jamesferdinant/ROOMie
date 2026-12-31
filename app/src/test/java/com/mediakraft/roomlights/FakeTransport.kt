package com.mediakraft.roomlights

import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.Transport
import com.mediakraft.roomlights.bluetooth.TransportInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.yield
import java.io.IOException

/** A transport the tests drive by hand. */
class FakeTransport : Transport {
    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected)
    override val state: StateFlow<ConnState> = _state

    private val _lines = MutableSharedFlow<String>(extraBufferCapacity = 64)
    override val lines: Flow<String> = _lines

    override val info: StateFlow<TransportInfo> = MutableStateFlow(TransportInfo(kind = "Fake"))
    override var logger: ((String) -> Unit)? = null

    /** When false, connect() stays in Connecting (the socket never opens). */
    var connectSucceeds = true
    var connectCalls = 0
    var closed = false

    /** Exactly what went over the wire, newline included. */
    val written = mutableListOf<String>()

    override suspend fun connect() {
        connectCalls++
        _state.value = ConnState.Connecting()
        yield() // opening a real socket takes time; lets observers see Connecting
        if (connectSucceeds) _state.value = ConnState.Connected
    }

    override suspend fun sendLine(line: String) {
        written += "$line\n"
    }

    override suspend fun sendBytes(bytes: ByteArray) {
        written += String(bytes)
    }

    override fun close() {
        closed = true
        _state.value = ConnState.Disconnected
    }

    /** The light says something. */
    fun receive(line: String) {
        check(_lines.tryEmit(line)) { "line buffer full" }
    }

    /** The link drops, like an IOException on read or write. */
    fun failWith(e: IOException) {
        _state.value = ConnState.Reconnecting(lastError = e.message ?: "IOException")
    }
}
