package com.mediakraft.roomlights.ui.lab

import com.mediakraft.roomlights.ui.components.AppSwitch

import com.mediakraft.roomlights.ui.components.GlassCard

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import com.mediakraft.roomlights.protocol.DeviceStatus
import com.mediakraft.roomlights.ui.theme.DemoColor
import com.mediakraft.roomlights.ui.theme.SurfaceHighColor
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.TransportInfo
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.data.ConnStats
import com.mediakraft.roomlights.data.FirmwareImage
import com.mediakraft.roomlights.data.FirmwareUpdate
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.data.SelfTest
import com.mediakraft.roomlights.data.SelfTestStep
import com.mediakraft.roomlights.ui.theme.ErrorColor
import com.mediakraft.roomlights.ui.theme.Success
import com.mediakraft.roomlights.ui.theme.TextMuted
import com.mediakraft.roomlights.ui.theme.Warning
import com.mediakraft.roomlights.data.TransportMode
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.DeviceInfo
import com.mediakraft.roomlights.ui.components.ConfirmDialog
import com.mediakraft.roomlights.ui.theme.MonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DeviceTab(repo: LightingRepository, onUseBluetooth: () -> Unit) {
    val info by repo.deviceInfo.collectAsState()
    val status by repo.deviceStatus.collectAsState()
    val connState by repo.connState.collectAsState()
    val transportInfo by repo.transportInfo.collectAsState()
    val stats by repo.stats.collectAsState()
    val mode by AppContainer.mode.collectAsState()
    val scope = rememberCoroutineScope()
    var showResetDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // the light at a glance first; the tools and the diagnostics follow
        LightCard(
            connState = connState,
            info = info,
            status = status,
            onRefresh = {
                scope.launch {
                    repo.send(Cmd.status())
                    repo.send(Cmd.getInfo())
                }
            }
        )

        if (info?.canWifi == true) com.mediakraft.roomlights.ui.live.WifiCard(repo = repo, connState = connState)

        FirmwareUpdateCard(repo = repo, connState = connState, info = info)

        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Demo mode", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "A simulated light, to try the app without the real one.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AppSwitch(
                    checked = mode == TransportMode.DEMO,
                    onCheckedChange = { isDemo ->
                        if (isDemo) AppContainer.useDemo() else onUseBluetooth()
                    }
                )
            }
        }

        SelfTestCard(repo = repo, connState = connState)

        ConnectionDebugCard(
            connState = connState,
            info = transportInfo,
            stats = stats,
            mode = mode,
            onUseBluetooth = onUseBluetooth
        )

        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Danger Zone", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                Button(
                    onClick = { showResetDialog = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Factory Reset Light")
                }
            }
        }

        if (showResetDialog) {
            ConfirmDialog(
                title = "Factory Reset Light",
                text = "Are you sure you want to factory reset the light controller? This will restore default settings.",
                onConfirm = {
                    scope.launch { repo.send(Cmd.factoryReset()) }
                },
                onDismiss = { showResetDialog = false }
            )
        }
    }
}

/** "3 h 12 min", "45 s" */
private fun uptimeText(seconds: Long): String = when {
    seconds >= 86_400 -> "${seconds / 86_400} d ${seconds % 86_400 / 3600} h"
    seconds >= 3600 -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
    seconds >= 60 -> "${seconds / 60} min"
    else -> "$seconds s"
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceHighColor)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

/** The light at a glance: whether it is connected, its firmware, and how it is doing. */
@Composable
private fun LightCard(connState: ConnState, info: DeviceInfo?, status: DeviceStatus?, onRefresh: () -> Unit) {
    val (dot, state) = when (connState) {
        is ConnState.Synced, is ConnState.Connected -> Success to "Connected"
        is ConnState.Demo -> DemoColor to "Demo (simulated light)"
        is ConnState.Updating -> Warning to "Updating firmware…"
        is ConnState.Connecting -> Warning to "Connecting…"
        is ConnState.Reconnecting -> Warning to "Reconnecting…"
        is ConnState.Error -> ErrorColor to "Problem: ${connState.reason.name.lowercase().replace('_', ' ')}"
        else -> TextMuted to "Not connected"
    }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(dot))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Room light", style = MaterialTheme.typography.titleLarge)
                    Text(state, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton(onClick = onRefresh) { Text("Refresh") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile("Firmware", info?.fw ?: "–", Modifier.weight(1f))
                StatTile("Running for", status?.let { uptimeText(it.uptime) } ?: "–", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile("Free memory", status?.let { "${it.heap / 1024} KB" } ?: "–", Modifier.weight(1f))
                StatTile("Last restart", status?.reset?.lowercase()?.replace('_', ' ') ?: "–", Modifier.weight(1f))
            }
            if (info != null || status != null) {
                Text(
                    listOfNotNull(
                        info?.let { "Protocol ${it.proto}" },
                        status?.let { "lowest free memory ${it.minHeap / 1024} KB" },
                        status?.let { "settings saved ${it.saves} times" }
                    ).joinToString(" · "),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private class PickedFirmware(val name: String, val bytes: ByteArray)

/** Reads the picked file, or says why it cannot be used. */
private fun readFirmware(context: Context, uri: Uri): Pair<PickedFirmware?, String?> {
    val name = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    } ?: uri.lastPathSegment ?: "firmware.bin"

    val bytes = try {
        context.contentResolver.openInputStream(uri)!!.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() <= FirmwareImage.MAX_BYTES) {
                val count = input.read(buffer)
                if (count < 0) break
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
    } catch (e: Exception) {
        return null to "Could not read $name: ${e.message}"
    }
    if (bytes.size > FirmwareImage.MAX_BYTES) return null to "$name is too big to be firmware for the light."
    FirmwareImage.problem(bytes)?.let { return null to it }
    return PickedFirmware(name, bytes) to null
}

@Composable
private fun FirmwareUpdateCard(repo: LightingRepository, connState: ConnState, info: DeviceInfo?) {
    val update by repo.firmwareUpdate.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var picked by remember { mutableStateOf<PickedFirmware?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val running = update as? FirmwareUpdate.Running
    val connected = connState is ConnState.Synced || connState is ConnState.Demo
    val supported = info?.ota != false

    // a sleeping phone can stall the transfer
    val view = LocalView.current
    DisposableEffect(running != null) {
        view.keepScreenOn = running != null
        onDispose { view.keepScreenOn = false }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val (firmware, problem) = withContext(Dispatchers.IO) { readFirmware(context, uri) }
                picked = firmware
                notice = problem
            }
        }
    }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Firmware update", style = MaterialTheme.typography.titleMedium)
            Text(
                "Sends a new firmware .bin to the light over Bluetooth. " +
                    "In the Arduino IDE: Sketch → Export Compiled Binary, then pick the plain .ino.bin here.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (running != null) {
                val fraction = if (running.total > 0) running.confirmed.toFloat() / running.total else 0f
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text(
                    "${(fraction * 100).toInt()} %  (${running.confirmed / 1024} / ${running.total / 1024} KB)",
                    fontFamily = MonoFontFamily,
                    fontSize = 12.sp
                )
                Text("Keep the phone near the light and do not switch the light off.", fontSize = 12.sp, color = Warning)
            } else {
                when (val u = update) {
                    is FirmwareUpdate.Done ->
                        Text("Update installed. The light is restarting and reconnects by itself.", color = Success, fontSize = 13.sp)
                    is FirmwareUpdate.Failed -> Text(u.text, color = ErrorColor, fontSize = 13.sp)
                    else -> {}
                }
            }
            notice?.let { Text(it, color = ErrorColor, fontSize = 13.sp) }
            if (!supported) Text(FirmwareImage.explain("NO_OTA_PARTITION"), color = Warning, fontSize = 13.sp)

            Button(
                onClick = {
                    notice = null
                    picker.launch(arrayOf("*/*")) // .bin has no reliable MIME type
                },
                enabled = connected && supported && running == null
            ) {
                Text(if (running != null) "Updating…" else "Choose firmware file")
            }
            if (!connected && running == null) {
                Text("Connect to the light first.", fontSize = 12.sp, color = TextMuted)
            }
        }
    }

    picked?.let { firmware ->
        ConfirmDialog(
            title = "Update firmware",
            text = "Send ${firmware.name} (${firmware.bytes.size / 1024} KB) to the light?\n\n" +
                "Installed now: ${info?.fw ?: "unknown"}. This takes one to two minutes; the lights go dark and " +
                "DESK 1 shows a blue progress bar. If anything goes wrong the light keeps its current firmware.",
            onConfirm = { repo.startFirmwareUpdate(firmware.bytes) },
            onDismiss = { picked = null }
        )
    }
}

@Composable
private fun SelfTestCard(repo: LightingRepository, connState: ConnState) {
    val selfTest = remember(repo) { SelfTest(repo) }
    val steps by selfTest.steps.collectAsState()
    val running by selfTest.running.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val started = steps.any { it.status != SelfTestStep.Status.PENDING }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Self-test", style = MaterialTheme.typography.titleMedium)
                Button(onClick = { scope.launch { selfTest.run() } }, enabled = !running) {
                    Text(if (running) "Running…" else "Run self-test")
                }
            }
            if (started) {
                steps.forEachIndexed { i, step ->
                    val (mark, color) = when (step.status) {
                        SelfTestStep.Status.PASS -> "✓" to Success
                        SelfTestStep.Status.FAIL -> "✗" to ErrorColor
                        SelfTestStep.Status.RUNNING -> "…" to Warning
                        SelfTestStep.Status.PENDING -> "·" to TextMuted
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(mark, color = color, fontSize = 13.sp, modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${i + 1}. ${step.name}", fontSize = 13.sp)
                            step.detail?.let { Text(it, fontSize = 12.sp, color = ErrorColor) }
                        }
                        step.millis?.let { Text("$it ms", fontFamily = MonoFontFamily, fontSize = 12.sp) }
                    }
                }
                if (!running) {
                    val passed = steps.count { it.status == SelfTestStep.Status.PASS }
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("$passed / ${steps.size} passed", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(onClick = {
                            clipboard.setText(AnnotatedString(selfTest.report(connState.toString())))
                        }) { Text("Copy report") }
                    }
                }
            }
        }
    }
}

private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

private fun yesNo(value: Boolean?) = when (value) {
    true -> "Y"
    false -> "N"
    null -> "–"
}

private fun time(millis: Long?) = if (millis == null) "never" else timeFormat.format(Date(millis))

fun debugInfoLines(connState: ConnState, info: TransportInfo?, stats: ConnStats): List<Pair<String, String>> = listOf(
    "Transport" to (info?.kind ?: "none"),
    "Permission granted" to yesNo(info?.permissionGranted),
    "Adapter on" to yesNo(info?.adapterOn),
    "Paired device" to listOfNotNull(info?.deviceName, info?.deviceMac).joinToString(" ").ifEmpty { "–" },
    "Socket method" to (info?.socketMethod ?: "–"),
    "ConnState" to connState.toString(),
    "Last error" to (stats.lastError ?: "none"),
    "Bytes in / out" to "${stats.bytesIn} / ${stats.bytesOut}",
    "Lines in / out" to "${stats.linesIn} / ${stats.linesOut}",
    "Last line" to "${stats.lastLine ?: "–"} (${time(stats.lastLineAt)})",
    "Last STATE" to time(stats.lastStateAt)
)

@Composable
private fun ConnectionDebugCard(
    connState: ConnState,
    info: TransportInfo?,
    stats: ConnStats,
    mode: TransportMode?,
    onUseBluetooth: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val lines = debugInfoLines(connState, info, stats)
    // the long list of details stays folded away until it is wanted
    var expanded by remember { mutableStateOf(false) }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Connection", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide details" else "Show details") }
            }
            if (expanded) lines.forEach { (label, value) ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = label,
                        modifier = Modifier.width(120.dp),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(text = value, fontFamily = MonoFontFamily, fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = {
                    if (mode == TransportMode.DEMO) AppContainer.useDemo() else onUseBluetooth()
                }) { Text("Reconnect") }
                OutlinedButton(onClick = { AppContainer.disconnect() }) { Text("Disconnect") }
                OutlinedButton(onClick = onUseBluetooth) { Text("Use Bluetooth") }
                OutlinedButton(onClick = { AppContainer.useDemo() }) { Text("Use Demo") }
                OutlinedButton(onClick = {
                    clipboard.setText(AnnotatedString(lines.joinToString("\n") { "${it.first}: ${it.second}" }))
                }) { Text("Copy debug info") }
            }
        }
    }
}
