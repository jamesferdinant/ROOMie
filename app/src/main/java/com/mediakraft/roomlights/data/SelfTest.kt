package com.mediakraft.roomlights.data

import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.LightState
import com.mediakraft.roomlights.protocol.Msg
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class SelfTestStep(
    val name: String,
    val status: Status = Status.PENDING,
    val millis: Long? = null,
    val detail: String? = null
) {
    enum class Status { PENDING, RUNNING, PASS, FAIL }
}

/**
 * Talks to the light (or the simulator) through the normal send path and checks every answer.
 * The state the light was in before the test is put back at the end.
 */
class SelfTest(
    private val repo: LightingRepository,
    private val clock: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val REPLY_TIMEOUT_MS = 2000L
        /** The mood the test plays for a moment; no saved preset has this number. */
        const val TEST_MOOD_ID = 65535
        /** Oldest protocol this app can talk to; newer firmware only adds commands. */
        const val MIN_PROTO = 10
        val STEP_NAMES = listOf(
            "PING → PONG (≤ 1 s)",
            "GET_INFO → INFO with PROTO ≥ 10",
            "GET_CONFIG → CONFIG with 4 lengths",
            "GET_STATE → STATE",
            "BED_ON → bed.on=1, BED_OFF → bed.on=0",
            "BED_COLOR 255 0 0 → bed.color=255,0,0",
            "MOOD_PLAY → MOOD in STATE, MOOD_OFF → MOOD=0",
            "DESK_ON → desk.on=1, DESK_OFF → desk.on=0",
            "STREAM ON 12 → ≥ 5 FRAMEs in 1 s",
            "TEST_STRIP 3 → ACK",
            "HELP → HELP lines + HELP_END"
        )
    }

    private val _steps = MutableStateFlow(STEP_NAMES.map { SelfTestStep(it) })
    val steps: StateFlow<List<SelfTestStep>> = _steps.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Sends [cmd] and waits for [await] to finish on the incoming messages. Null = not sent or timed out. */
    private suspend fun <T> request(cmd: String, timeoutMs: Long = REPLY_TIMEOUT_MS, await: suspend (Flow<Msg>) -> T): T? =
        coroutineScope {
            // subscribed before the command leaves, so a fast answer cannot be missed
            val answer = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(timeoutMs) { await(repo.incoming) } }
            if (!repo.send(cmd)) {
                answer.cancel()
                null
            } else {
                answer.await()
            }
        }

    /** Sends [cmd] and waits for its ACK and for a STATE matching [check], in either order. */
    private suspend fun commandThenState(cmd: String, check: (LightState) -> Boolean): Boolean {
        var acked = false
        var matched = false
        return request(cmd) { incoming ->
            incoming.first { msg ->
                if (msg is Msg.Ack && msg.command.equals(cmd, ignoreCase = true)) acked = true
                if (msg is Msg.State && check(msg.state)) matched = true
                acked && matched
            }
        } != null
    }

    private suspend fun ack(cmd: String): Boolean =
        request(cmd) { it.first { msg -> msg is Msg.Ack && msg.command.equals(cmd, ignoreCase = true) } } != null

    private suspend fun step(index: Int, body: suspend () -> String?) {
        _steps.update { list -> list.mapIndexed { i, s -> if (i == index) s.copy(status = SelfTestStep.Status.RUNNING) else s } }
        val startedAt = clock()
        val failure = try {
            body()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
        val took = clock() - startedAt
        _steps.update { list ->
            list.mapIndexed { i, s ->
                if (i != index) s
                else s.copy(status = if (failure == null) SelfTestStep.Status.PASS else SelfTestStep.Status.FAIL, millis = took, detail = failure)
            }
        }
    }

    suspend fun run() {
        if (_running.value) return
        _running.value = true
        _steps.value = STEP_NAMES.map { SelfTestStep(it) }
        var before: LightState? = null
        try {
            step(0) {
                if (request(Cmd.ping(), timeoutMs = 1000) { it.first { msg -> msg is Msg.Pong } } == null) "no PONG within 1 s" else null
            }
            step(1) {
                val info = request(Cmd.getInfo()) { it.first { msg -> msg is Msg.Info } } as Msg.Info?
                when {
                    info == null -> "no INFO"
                    info.info.proto < MIN_PROTO -> "PROTO=${info.info.proto}: this app needs newer firmware (PROTO $MIN_PROTO or later)"
                    else -> null
                }
            }
            step(2) {
                val config = request(Cmd.getConfig()) { it.first { msg -> msg is Msg.Config } } as Msg.Config?
                when {
                    config == null -> "no CONFIG"
                    config.config.len.size < 4 -> "${config.config.len.size} lengths, expected at least 4"
                    else -> null
                }
            }
            step(3) {
                val state = request(Cmd.getState()) { it.first { msg -> msg is Msg.State } } as Msg.State?
                before = state?.state
                if (state == null) "no STATE" else null
            }
            step(4) {
                when {
                    !commandThenState(Cmd.bedOn()) { it.bed.on } -> "BED_ON was not confirmed"
                    !commandThenState(Cmd.bedOff()) { !it.bed.on } -> "BED_OFF was not confirmed"
                    else -> null
                }
            }
            step(5) {
                val cmd = Cmd.bedColor(255, 0, 0)
                val ok = commandThenState(cmd) { it.bed.color.r == 255 && it.bed.color.g == 0 && it.bed.color.b == 0 }
                before?.bed?.color?.let { repo.send(Cmd.bedColor(it.r, it.g, it.b)) }
                if (ok) null else "$cmd was not confirmed"
            }
            step(6) {
                // a short test mood on the desk, then back to the plain desk light
                val colors = Cmd.moodColors(listOf(0x2040FF, 0xFF2080))
                val play = Cmd.moodPlay(TEST_MOOD_ID, "fade", 30, 300, 50, 100)
                when {
                    !ack(colors) -> "no ACK|$colors"
                    !commandThenState(play) { it.moodId == TEST_MOOD_ID } -> "MOOD_PLAY was not confirmed"
                    !commandThenState(Cmd.moodOff()) { it.moodId == 0 } -> "MOOD_OFF was not confirmed"
                    else -> null
                }
            }
            step(7) {
                when {
                    !commandThenState(Cmd.deskOn()) { it.desk.on } -> "DESK_ON was not confirmed"
                    !commandThenState(Cmd.deskOff()) { !it.desk.on } -> "DESK_OFF was not confirmed"
                    else -> null
                }
            }
            step(8) {
                var frames = 0
                val acked = ack(Cmd.streamOn(12))
                // only FRAMEs of the configured length are parsed into Msg.Frame
                withTimeoutOrNull(1000) { repo.incoming.collect { if (it is Msg.Frame) frames++ } }
                ack(Cmd.streamOff())
                when {
                    !acked -> "no ACK|STREAM ON 12"
                    frames < 5 -> "$frames valid FRAMEs in 1 s, expected at least 5"
                    else -> null
                }
            }
            step(9) { if (ack(Cmd.testStrip(3))) null else "no ACK|TEST_STRIP 3" }
            step(10) {
                var lines = 0
                val ended = request(Cmd.help()) { incoming ->
                    incoming.first { msg ->
                        if (msg is Msg.Help) lines++
                        msg is Msg.HelpEnd
                    }
                } != null
                when {
                    !ended -> "no HELP_END"
                    lines == 0 -> "no HELP lines"
                    else -> null
                }
            }
        } finally {
            withContext(NonCancellable) {
                before?.let { restore(it) }
                repo.resumeStreaming()
                _running.value = false
            }
        }
    }

    /** Puts the light back the way it was before the test. */
    private suspend fun restore(state: LightState) {
        val bed = state.bed
        val desk = state.desk
        repo.send(Cmd.bedColor(bed.color.r, bed.color.g, bed.color.b))
        repo.send(Cmd.bedBrightness(bed.brightness))
        repo.send(if (bed.on) Cmd.bedOn() else Cmd.bedOff())
        repo.send(Cmd.deskColor(desk.color.r, desk.color.g, desk.color.b))
        repo.send(Cmd.deskBrightness(desk.brightness))
        repo.send(if (desk.on) Cmd.deskOn() else Cmd.deskOff())
    }

    fun report(connState: String): String = buildString {
        appendLine("Room Lights self-test · $connState")
        _steps.value.forEachIndexed { i, s ->
            val mark = when (s.status) {
                SelfTestStep.Status.PASS -> "✓"
                SelfTestStep.Status.FAIL -> "✗"
                SelfTestStep.Status.RUNNING -> "…"
                SelfTestStep.Status.PENDING -> "·"
            }
            append("$mark ${i + 1}. ${s.name}")
            s.millis?.let { append(" (${it} ms)") }
            s.detail?.let { append(" — $it") }
            appendLine()
        }
        val passed = _steps.value.count { it.status == SelfTestStep.Status.PASS }
        append("$passed / ${_steps.value.size} passed")
    }
}
