package com.mediakraft.roomlights.data

import android.content.Context
import android.util.Log
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.DemoTransport
import com.mediakraft.roomlights.bluetooth.SppTransport
import com.mediakraft.roomlights.protocol.LightState
import com.mediakraft.roomlights.protocol.Msg
import com.mediakraft.roomlights.protocol.Zone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.mediakraft.roomlights.widget.RoomWidgetProvider

enum class TransportMode { BLUETOOTH, DEMO }

/**
 * Owns the one [LightingRepository] and is the only place that constructs a Transport.
 */
object AppContainer {
    lateinit var prefsRepository: PrefsRepository
        private set
    lateinit var lightingRepository: LightingRepository
        private set

    private lateinit var appContext: Context
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /** null = the user has not chosen yet (show onboarding). */
    private val _mode = MutableStateFlow<TransportMode?>(null)
    val mode: StateFlow<TransportMode?> = _mode.asStateFlow()

    /** False until the saved mode has been read, so the UI does not flash the onboarding screen. */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** Where the DESK strips sit on the desk; edited in the desk builder. */
    private val _deskLayout = MutableStateFlow(DeskLayout.Default)
    val deskLayout: StateFlow<DeskLayout> = _deskLayout.asStateFlow()

    fun saveDeskLayout(layout: DeskLayout) {
        _deskLayout.value = layout
        scope.launch { prefsRepository.saveDeskLayout(DeskLayout.toJson(layout)) }
    }

    /** Desk presets saved on the phone (the light itself only stores one look for the whole desk). */
    private val _deskPresets = MutableStateFlow<List<DeskPreset>>(emptyList())
    val deskPresets: StateFlow<List<DeskPreset>> = _deskPresets.asStateFlow()

    /** Adds the preset, or replaces the one with the same id. */
    fun saveDeskPreset(preset: DeskPreset) {
        val old = _deskPresets.value
        storeDeskPresets(if (old.any { it.id == preset.id }) old.map { if (it.id == preset.id) preset else it } else old + preset)
    }

    fun deleteDeskPreset(id: Long) = storeDeskPresets(_deskPresets.value.filter { it.id != id })

    private fun storeDeskPresets(presets: List<DeskPreset>) {
        _deskPresets.value = presets
        scope.launch { prefsRepository.saveDeskPresets(DeskPreset.listToJson(presets)) }
    }

    private var applyJob: Job? = null

    /** Puts a preset on the light: the desk effect, then every desk strip's own colour. */
    fun applyDeskPreset(preset: DeskPreset) {
        applyJob?.cancel()
        applyJob = scope.launch {
            val repo = lightingRepository
            val strips = if (repo.deviceInfo.value?.canEditStrips == true) repo.stripConfig.value.inZone(Zone.DESK) else emptyList()
            for (cmd in preset.commands(strips, repo.deviceInfo.value?.canStripFx == true)) {
                if (!repo.send(cmd)) break
                delay(APPLY_GAP_MS)
            }
        }
    }

    /** Pause between the commands of a preset, so the light answers each one before the next arrives. */
    private const val APPLY_GAP_MS = 40L

    /** Mood presets saved on the phone; the light plays one at a time and animates it by itself. */
    private val _moodPresets = MutableStateFlow<List<MoodPreset>>(emptyList())
    val moodPresets: StateFlow<List<MoodPreset>> = _moodPresets.asStateFlow()

    /** Adds the preset, or replaces the one with the same id. */
    fun saveMoodPreset(preset: MoodPreset) {
        val old = _moodPresets.value
        storeMoodPresets(if (old.any { it.id == preset.id }) old.map { if (it.id == preset.id) preset else it } else old + preset)
    }

    fun deleteMoodPreset(id: Long) = storeMoodPresets(_moodPresets.value.filter { it.id != id })

    private fun storeMoodPresets(presets: List<MoodPreset>) {
        _moodPresets.value = presets
        scope.launch { prefsRepository.saveMoodPresets(MoodPreset.listToJson(presets)) }
    }

    enum class MoodResult(val message: String?) {
        PLAYING(null),
        NOT_SENT(null), // the repository already said why ("Not connected to the light")
        NEEDS_UPDATE("Mood Light needs the final firmware 4.0.0 on the light."),
        REJECTED("The light did not accept this mood. It may need the final firmware 4.0.0."),
        NO_REPLY("The light did not answer. The mood may not be playing.")
    }

    /**
     * Sends the mood to the light and waits for the light itself to confirm it.
     * Only [MoodResult.PLAYING] means the light is playing it.
     */
    suspend fun playMood(preset: MoodPreset): MoodResult {
        val repo = lightingRepository
        if (repo.deviceInfo.value?.canMood == false) return MoodResult.NEEDS_UPDATE
        // UNDISPATCHED: listening before the first line is written
        val reply = scope.async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(MOOD_REPLY_TIMEOUT_MS) {
                repo.incoming.first {
                    (it is Msg.Ack && it.command.startsWith("MOOD_PLAY", ignoreCase = true)) ||
                        (it is Msg.Error && it.command.startsWith("MOOD_", ignoreCase = true))
                }
            }
        }
        for (cmd in preset.commands()) {
            if (!repo.send(cmd)) {
                reply.cancel()
                return MoodResult.NOT_SENT
            }
            delay(APPLY_GAP_MS)
        }
        return when (reply.await()) {
            is Msg.Ack -> MoodResult.PLAYING
            is Msg.Error -> MoodResult.REJECTED
            else -> MoodResult.NO_REPLY
        }
    }

    private const val MOOD_REPLY_TIMEOUT_MS = 3000L

    /**
     * A control of the mood that is playing was moved: the preset keeps the new value and the
     * light follows quickly, whatever transition time the preset has.
     */
    fun adjustMood(preset: MoodPreset) {
        saveMoodPreset(preset)
        scope.launch {
            for (cmd in preset.copy(transitionMs = MOOD_ADJUST_MS).commands()) {
                if (!lightingRepository.send(cmd)) break
            }
        }
    }

    private const val MOOD_ADJUST_MS = 300

    /**
     * Another phone started or changed the mood that is playing: this phone's copy of that mood
     * takes the same look, so its controls show what the light really does. A mood this phone
     * does not have is added. The name and the transition time stay this phone's own.
     */
    private fun followMood(set: Msg.MoodSet) {
        val old = _moodPresets.value
        val mine = old.firstOrNull { it.wireId == set.id }
        val now = (mine ?: MoodPreset(id = set.id - 1L, name = SHARED_MOOD_NAME)).copy(
            colors = set.colors.take(MoodPreset.MAX_COLORS),
            brightness = set.brightness,
            effect = set.effect,
            speed = set.speed,
            saturation = set.saturation
        )
        if (now != mine) saveMoodPreset(now)
    }

    private const val SHARED_MOOD_NAME = "Shared mood"

    @Volatile private var stripPower = StripPower()

    /** Turns one strip (its slot number from the CONFIG, 1-based) on or off. */
    fun setStripEnabled(strip: Int, on: Boolean) {
        scope.launch { lightingRepository.send(stripPower.command(strip, on)) }
    }

    fun init(context: Context) {
        if (::prefsRepository.isInitialized) return
        appContext = context.applicationContext
        prefsRepository = PrefsRepository(appContext)
        lightingRepository = LightingRepository()
        lightingRepository.logSink = { entry ->
            val arrow = when (entry.direction) {
                LogEntry.Direction.SENT -> "→"
                LogEntry.Direction.RECEIVED -> "←"
                LogEntry.Direction.INFO -> "·"
            }
            Log.d("RoomLights", "$arrow ${entry.text.take(200)}")
        }
        scope.launch {
            StripPower.parse(prefsRepository.stripOnLengths.first())?.let { stripPower = StripPower(it) }
            lightingRepository.stripConfig.collect { config ->
                // only what the light itself reported counts, not the placeholder before the first CONFIG
                if (lightingRepository.stats.value.linesIn > 0 && stripPower.observe(config.len)) {
                    prefsRepository.saveStripOnLengths(stripPower.toCsv())
                }
            }
        }
        scope.launch {
            prefsRepository.deskLayoutJson.first()?.let { saved ->
                DeskLayout.fromJson(saved)?.let { _deskLayout.value = it }
            }
        }
        scope.launch {
            prefsRepository.deskPresetsJson.first()?.let { _deskPresets.value = DeskPreset.listFromJson(it) }
        }
        scope.launch {
            // a new install starts with the example moods; an emptied list stays empty
            val saved = prefsRepository.moodPresetsJson.first()
            val seed = prefsRepository.moodSeed.first()?.toIntOrNull() ?: 1
            if (saved == null) {
                _moodPresets.value = MoodPreset.Defaults
            } else {
                // the examples follow a newer version once: new ones are added, dropped ones leave
                // (unless they were renamed); after that the list is entirely the user's
                val retired = MoodPreset.retiredSince(seed)
                val old = MoodPreset.listFromJson(saved)
                val kept = old.filterNot { retired[it.id] == it.name }
                val added = MoodPreset.addedSince(seed).filter { extra -> kept.none { it.id == extra.id } }
                if (added.isEmpty() && kept.size == old.size) _moodPresets.value = old else storeMoodPresets(kept + added)
            }
            if (seed < MoodPreset.SEED_VERSION) prefsRepository.saveMoodSeed(MoodPreset.SEED_VERSION)

            // only now that this phone's moods are loaded: follow what another phone plays
            lightingRepository.incoming.collect { if (it is Msg.MoodSet) followMood(it) }
        }
        scope.launch {
            when (prefsRepository.transportMode.first()) {
                TransportMode.DEMO.name -> useDemo()
                TransportMode.BLUETOOTH.name -> useBluetooth()
            }
            _ready.value = true
        }
        scope.launch {
            // the home-screen widget looks like the light: redrawn when what it shows changes
            // (on/off, the colours, the mood, the strips), at most a few times a second
            combine(lightingRepository.lightState, lightingRepository.stripConfig, _moodPresets) { s, config, moods ->
                s?.let { listOf(it.bed.on, it.bed.color, it.desk.on, it.desk.color, it.moodId, config.strips, moods) }
            }
                .distinctUntilChanged()
                .conflate()
                .collect {
                    // nothing known yet (the app just started): the widget keeps its last look
                    if (it != null) RoomWidgetProvider.show(appContext)
                    delay(300)
                }
        }
    }

    // ---- the home-screen widget ----

    /** True while a transport is set: the app is connected, or trying to be. */
    @Volatile private var linkWanted = false

    /** True after the link was dropped because only the widget had used it: the app's screen makes it again. */
    @Volatile private var droppedWhileIdle = false
    @Volatile private var uiVisible = false
    private var idleJob: Job? = null

    /**
     * The light's state once it is connected and has reported it. Connects first when the link
     * was dropped. Never returns when the light cannot be reached: call it with a timeout.
     */
    suspend fun awaitLight(): LightState {
        ready.first { it }
        idleJob?.cancel()
        if (!linkWanted) reconnect()
        val repo = lightingRepository
        repo.connState.first { it is ConnState.Synced || it is ConnState.Demo }
        return repo.lightState.first { it != null }!!
    }

    /**
     * A widget tap is done. With the app's screen closed nobody needs the link any more, and the
     * light only has room for two phones: it is let go after a moment (another tap may follow).
     */
    fun widgetDone() {
        if (uiVisible) return
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(WIDGET_IDLE_MS)
            if (!uiVisible && _mode.value == TransportMode.BLUETOOTH && linkWanted) {
                disconnect()
                droppedWhileIdle = true
            }
        }
    }

    private const val WIDGET_IDLE_MS = 20_000L

    fun uiStarted() {
        uiVisible = true
        idleJob?.cancel()
        if (droppedWhileIdle) reconnect()
    }

    fun uiStopped() {
        uiVisible = false
    }

    /** Demo mode is only ever entered because the user asked for it. */
    fun useDemo() {
        linkWanted = true
        droppedWhileIdle = false
        _mode.value = TransportMode.DEMO
        scope.launch { prefsRepository.saveTransportMode(TransportMode.DEMO.name) }
        lightingRepository.setTransport(DemoTransport())
    }

    fun useBluetooth() {
        linkWanted = true
        droppedWhileIdle = false
        _mode.value = TransportMode.BLUETOOTH
        scope.launch {
            prefsRepository.saveTransportMode(TransportMode.BLUETOOTH.name)
            val savedMac = prefsRepository.deviceMac.first()
            val savedIp = prefsRepository.lightIp.first()
            // Wi-Fi when the light is on the home network, else Bluetooth
            lightingRepository.setTransport(
                com.mediakraft.roomlights.bluetooth.AutoTransport(
                    appContext, savedMac, savedIp,
                    onDeviceResolved = { mac, name -> scope.launch { prefsRepository.saveDevice(mac, name) } },
                    onIpFound = { ip -> scope.launch { prefsRepository.saveLightIp(ip) } }
                )
            )
        }
    }

    /** The lights paired with this phone (address to name); more than one when a test board is paired too. */
    fun pairedLights(): List<Pair<String, String>> = try {
        val manager = appContext.getSystemService(android.bluetooth.BluetoothManager::class.java)
        manager?.adapter?.bondedDevices.orEmpty()
            .filter { it.name?.startsWith("RoomLights") == true }
            .map { it.address to (it.name ?: SppTransport.DEVICE_NAME) }
            .sortedBy { it.first }
    } catch (e: SecurityException) {
        emptyList()
    }

    /** Talks to this light from now on (it is saved, so the app comes back to it). */
    fun useLight(mac: String, name: String) {
        scope.launch {
            prefsRepository.saveDevice(mac, name)
            useBluetooth()
        }
    }

    /** Starts over with a fresh transport of the current kind. */
    fun reconnect() {
        when (_mode.value) {
            TransportMode.DEMO -> useDemo()
            TransportMode.BLUETOOTH -> useBluetooth()
            null -> {}
        }
    }

    fun disconnect() {
        linkWanted = false
        droppedWhileIdle = false
        lightingRepository.setTransport(null)
    }
}
