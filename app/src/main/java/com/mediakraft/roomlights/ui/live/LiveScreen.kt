package com.mediakraft.roomlights.ui.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.SyncSettings
import com.mediakraft.roomlights.ui.components.SegmentedTabs
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import com.mediakraft.roomlights.ui.components.GlassCard
import com.mediakraft.roomlights.ui.components.LedRow
import com.mediakraft.roomlights.ui.components.SectionLabel
import com.mediakraft.roomlights.ui.components.rememberSmoothedFrame
import com.mediakraft.roomlights.ui.theme.ErrorColor
import com.mediakraft.roomlights.ui.theme.Success
import com.mediakraft.roomlights.ui.theme.TextMuted
import com.mediakraft.roomlights.ui.theme.Warning
import kotlinx.coroutines.launch

/**
 * Screen and music sync: what is streaming to the light right now, how bright it may be,
 * what the strips show, and the Wi-Fi the PC needs to reach the light.
 */
@Composable
fun LiveScreen() {
    val repo = AppContainer.lightingRepository
    val lightState by repo.lightState.collectAsState()
    val connState by repo.connState.collectAsState()
    val transportInfo by repo.transportInfo.collectAsState()
    val frame by repo.currentFrame.collectAsState()
    val config by repo.stripConfig.collectAsState()
    val info by repo.deviceInfo.collectAsState()
    val scope = rememberCoroutineScope()

    val live = if (connState.canSend) lightState?.live ?: "off" else "off"
    val smoothed = rememberSmoothedFrame(frame)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .padding(bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // ---- what is playing ----
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val dot = when (live) {
                        "screen", "music" -> MaterialTheme.colorScheme.primary
                        else -> TextMuted
                    }
                    Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(10.dp))
                    SectionLabel(if (live == "off") "Nothing streaming" else "Live now")
                }
                Text(
                    when (live) {
                        "screen" -> "PC screen sync"
                        "music" -> "Music sync"
                        else -> "Ready for sync"
                    },
                    fontSize = 28.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    when (live) {
                        "screen" -> "The desk strips follow the PC screen. Picking a mood or a desk colour takes the light back too."
                        "music" -> "The strips react to the music."
                        else -> "Start ROOMie Sync on the PC and press Start: the desk strips copy the screen."
                    },
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (live != "off") {
                    Button(
                        onClick = { scope.launch { repo.send(Cmd.liveStop()) } },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Stop sync") }
                }
            }
        }

        // ---- brightness of the sync ----
        if (info?.canWifi == true) {
            val sent = lightState?.liveBri ?: 100
            var bri by remember(sent) { mutableFloatStateOf(sent.toFloat()) }
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Sync brightness", style = MaterialTheme.typography.titleMedium)
                        Text("${bri.toInt()} %", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Slider(
                        value = bri,
                        onValueChange = { bri = it },
                        onValueChangeFinished = { scope.launch { repo.send(Cmd.liveBri(bri.toInt())) } },
                        valueRange = 0f..100f,
                        enabled = connState.canSend
                    )
                    Text("Dims or brightens whatever the PC or the music sends.", fontSize = 12.sp, color = TextMuted)
                }
            }
        }

        // ---- how the PC picks the colours (the light passes it on to the PC app) ----
        val syncNow by repo.sync.collectAsState()
        syncNow?.let { cur -> SyncSettingsCard(cur, enabled = connState.canSend) { next -> scope.launch { repo.send(Cmd.syncSet(next)) } } }

        // ---- what the strips show ----
        if (config.strips.isNotEmpty()) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("On the strips", style = MaterialTheme.typography.titleMedium)
                    config.strips.forEach { strip ->
                        LedRow(label = config.label(strip.number), ledCount = strip.leds) { i ->
                            smoothed.color(strip.number - 1, i) ?: Color.Black
                        }
                    }
                }
            }
        }

        // ---- the link and the Wi-Fi ----
        val via = transportInfo?.kind
        Text(
            when {
                !connState.canSend -> "Not connected to the light"
                via == "Wi-Fi" -> "Connected over Wi-Fi · ${transportInfo?.deviceMac.orEmpty()}"
                else -> "Connected over Bluetooth"
            },
            fontSize = 12.sp,
            color = TextMuted,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        if (info?.canWifi == true) WifiCard(repo = repo, connState = connState)
    }
}

/** Mode, screen area, speed and the pure-colour threshold of the PC's screen sync. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncSettingsCard(cur: SyncSettings, enabled: Boolean, onChange: (SyncSettings) -> Unit) {
    var lock by remember(cur.lock) { mutableFloatStateOf(cur.lock.toFloat()) }
    var speed by remember(cur.speed) { mutableFloatStateOf(cur.speed.toFloat()) }
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Screen sync", style = MaterialTheme.typography.titleMedium)

            SectionLabel("Mode")
            SegmentedTabs(
                items = listOf("Smart colour", "Screen edges"),
                selectedIndex = if (cur.mode == "edges") 1 else 0,
                onTabSelected = { if (enabled) onChange(cur.copy(mode = if (it == 1) "edges" else "smart")) }
            )
            Text(
                if (cur.mode == "edges") "Each strip copies the edge of the screen it is mapped to on the PC."
                else "One steady colour for the room: the colour that fills the chosen area. Black screen, black light.",
                fontSize = 12.sp,
                color = TextMuted
            )

            if (cur.mode != "edges") {
                SectionLabel("Screen area")
                val areas = listOf("full" to "Full screen", "center" to "Centre", "top" to "Top", "bottom" to "Bottom", "left" to "Left", "right" to "Right")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    areas.forEach { (key, label) ->
                        FilterChip(
                            selected = cur.area == key,
                            onClick = { if (enabled) onChange(cur.copy(area = key)) },
                            label = { Text(label) }
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    SectionLabel("Speed")
                    Text(if (speed < 34) "calm" else if (speed > 66) "fast" else "normal", fontSize = 12.sp, color = TextMuted)
                }
                Slider(
                    value = speed,
                    onValueChange = { speed = it },
                    onValueChangeFinished = { onChange(cur.copy(speed = speed.toInt())) },
                    valueRange = 0f..100f,
                    enabled = enabled
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    SectionLabel("Pure colour from")
                    Text(if (lock >= 99.5f) "never" else "${lock.toInt()} % of the screen", fontSize = 12.sp, color = TextMuted)
                }
                Slider(
                    value = lock,
                    onValueChange = { lock = it },
                    onValueChangeFinished = { onChange(cur.copy(lock = lock.toInt())) },
                    valueRange = 30f..100f,
                    enabled = enabled
                )
                Text("When one colour fills this much of the area, the strips show it pure (mostly red: red).", fontSize = 12.sp, color = TextMuted)
            }
        }
    }
}

/** The phone's own Wi-Fi: its name, and whether it is on 5 GHz (the light only does 2.4 GHz). */
private fun phoneWifi(context: Context): Pair<String?, Boolean> {
    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null to false
    @Suppress("DEPRECATION") val ci = wm.connectionInfo ?: return null to false
    @Suppress("DEPRECATION") val name = ci.ssid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    return name to (ci.frequency > 4900)
}

/**
 * The light's home Wi-Fi: handed over once (over Bluetooth), then the light joins it at every start.
 * The light runs Wi-Fi OR Bluetooth (both do not fit in its memory): Bluetooth only when the Wi-Fi is not there.
 */
@Composable
fun WifiCard(repo: LightingRepository, connState: ConnState) {
    val wifi by repo.wifi.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var ssid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var phoneOn5GHz by remember { mutableStateOf(false) }
    val w = wifi

    fun startEditing() {
        val (name, fiveGhz) = phoneWifi(context)
        ssid = name ?: w?.ssid.orEmpty()
        phoneOn5GHz = fiveGhz && name != null
        password = ""
        editing = true
    }
    // reading the phone's Wi-Fi name needs the location permission
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { startEditing() }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Wi-Fi", style = MaterialTheme.typography.titleMedium)
            val name = "“${w?.ssid.orEmpty()}”"
            val (line, color) = when (w?.state) {
                "CONNECTED" -> "On $name · ${w.ip} · signal ${w.rssi} dBm" to Success
                "CONNECTING" -> "Joining $name…" to Warning
                "RESTARTING" -> "The light restarts to join the Wi-Fi…" to Warning
                "NOT_FOUND" -> "$name was not found, so the light uses Bluetooth. Is the router on, and on 2.4 GHz?" to Warning
                "BAD_PASSWORD" -> "$name refused the password, so the light uses Bluetooth." to ErrorColor
                "OFF" -> "Not set up. The light uses Bluetooth." to TextMuted
                "BLUETOOTH" -> "Bluetooth mode, switched by hand. The Wi-Fi stays off until you go back to it (or the light restarts)." to Warning
                else -> "…" to TextMuted
            }
            Text(line, fontSize = 13.sp, color = color)
            Text(
                "With Wi-Fi the PC can sync the screen to the lights. The light uses Wi-Fi or Bluetooth: Bluetooth only when the Wi-Fi is not there. Phone can't reach it (VPN)? Switch the light on and off 3 times quickly, or hold its BOOT button 3 s: it blinks blue until the app connects over Bluetooth.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (editing) {
                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it.take(32) },
                    label = { Text("Wi-Fi name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (phoneOn5GHz) {
                    Text(
                        "Your phone is on this network at 5 GHz. The light can only use 2.4 GHz, so it works only if the router sends this name on 2.4 GHz too (most do).",
                        fontSize = 12.sp,
                        color = Warning
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.take(63) },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } },
                    modifier = Modifier.fillMaxWidth()
                )
                val valid = ssid.isNotBlank() && (password.isEmpty() || password.length >= 8)
                if (password.isNotEmpty() && password.length < 8) Text("A Wi-Fi password has at least 8 characters.", fontSize = 12.sp, color = Warning)
                Text("The light restarts to join it (a few seconds).", fontSize = 12.sp, color = TextMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = valid && connState.canSend,
                        onClick = { scope.launch { if (repo.send(Cmd.wifiSet(ssid.trim(), password))) editing = false } }
                    ) { Text("Connect") }
                    OutlinedButton(onClick = { editing = false }) { Text("Cancel") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = connState.canSend,
                        onClick = {
                            if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startEditing()
                            else askLocation.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                        }
                    ) { Text(if (w == null || w.state == "OFF") "Set up Wi-Fi" else "Change") }
                    if (w?.state == "NOT_FOUND" || w?.state == "BAD_PASSWORD") {
                        OutlinedButton(enabled = connState.canSend, onClick = { scope.launch { repo.send(Cmd.wifiRetry()) } }) { Text("Try again") }
                    }
                    if (w?.state == "BLUETOOTH") {
                        OutlinedButton(enabled = connState.canSend, onClick = { scope.launch { repo.send(Cmd.wifiRetry()) } }) { Text("Back to Wi-Fi") }
                    }
                    if (w?.state == "CONNECTED") {
                        OutlinedButton(enabled = connState.canSend, onClick = { scope.launch { repo.send(Cmd.btMode()) } }) { Text("Use Bluetooth") }
                    }
                    if (w != null && w.state != "OFF") {
                        OutlinedButton(enabled = connState.canSend, onClick = { scope.launch { repo.send(Cmd.wifiForget()) } }) { Text("Forget") }
                    }
                }
            }
        }
    }
}
