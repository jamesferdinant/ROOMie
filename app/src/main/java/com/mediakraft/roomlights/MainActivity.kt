package com.mediakraft.roomlights

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.mediakraft.roomlights.bluetooth.ConnError
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.bluetooth.SppTransport
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.ui.bed.BedScreen
import com.mediakraft.roomlights.ui.desk.DeskScreen
import com.mediakraft.roomlights.ui.lab.LabScreen
import com.mediakraft.roomlights.ui.mood.MoodScreen
import com.mediakraft.roomlights.ui.shell.*
import com.mediakraft.roomlights.ui.theme.RoomLightsTheme
import com.mediakraft.roomlights.ui.theme.accentFor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

class MainActivity : ComponentActivity() {
    // counts every return to the screen, so the live frames are asked for again
    private var startCount by mutableIntStateOf(0)

    override fun onStart() {
        super.onStart()
        AppContainer.uiStarted()
        startCount++
    }

    // nobody sees the preview: the light must not keep sending frames to a sleeping phone
    override fun onStop() {
        super.onStop()
        AppContainer.uiStopped()
        AppContainer.lightingRepository.setStreaming(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // the room behind the app runs under the status and navigation bars
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        val repo = AppContainer.lightingRepository

        setContent {
            val connState by repo.connState.collectAsState()
            val lightState by repo.lightState.collectAsState()
            val moods by AppContainer.moodPresets.collectAsState()

            // ---- what the lights are doing, for the room behind the app and the accent colour ----
            fun lit(rgb: Int, strength: Float) = Color(0xFF000000.toInt() or rgb).copy(alpha = strength.coerceIn(0f, 1f))
            val live = connState.canSend
            val bedState = lightState?.bed?.takeIf { live }
            val deskState = lightState?.desk?.takeIf { live }
            val playingId = if (live) lightState?.moodId ?: 0 else 0
            val mood = moods.firstOrNull { playingId != 0 && it.wireId == playingId }
            val moodOnBed = mood != null && lightState?.moodBed == true

            val (deskA, deskB) = when {
                mood != null -> {
                    val strength = 0.4f + 0.6f * mood.brightness / 100f
                    val colors = mood.colors.ifEmpty { listOf(0xFFFFFF) }
                    lit(colors.first(), strength) to lit(colors.last(), strength)
                }
                deskState?.on == true -> {
                    val c = deskState.color
                    val one = lit((c.r shl 16) or (c.g shl 8) or c.b, 0.35f + 0.65f * deskState.brightness / 100f)
                    one to one.copy(alpha = one.alpha * 0.6f)
                }
                else -> Color.Transparent to Color.Transparent
            }
            val bedGlow = when {
                moodOnBed -> deskB
                bedState != null && bedState.level > 0 -> {
                    val c = bedState.color
                    lit((c.r shl 16) or (c.g shl 8) or c.b, 0.3f + 0.7f * bedState.level / 100f)
                }
                else -> Color.Transparent
            }

            // the controls take their tint from the light, once it has stopped changing
            val accentSource = listOf(deskA, bedGlow).firstOrNull { it.alpha > 0.02f }
            var settledSource by remember { mutableStateOf(accentSource) }
            LaunchedEffect(accentSource) {
                delay(450)
                settledSource = accentSource
            }
            val accent by animateColorAsState(accentFor(settledSource), tween(900), label = "accent")

            RoomLightsTheme(accent = accent) {
                val mode by AppContainer.mode.collectAsState()
                val ready by AppContainer.ready.collectAsState()
                val info by repo.transportInfo.collectAsState()
                val stats by repo.stats.collectAsState()
                var showDeviceSheet by remember { mutableStateOf(false) }
                val snackbarHostState = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()

                val tabs = AppTab.entries
                val pagerState = rememberPagerState { tabs.size }
                val currentTab = tabs[pagerState.currentPage]
                // a page that needs sideways drags itself (the desk builder) holds the swipe
                var swipeLocked by remember { mutableStateOf(false) }

                // live LED frames are only needed where a preview shows them
                LaunchedEffect(pagerState.settledPage, startCount) {
                    val tab = tabs[pagerState.settledPage]
                    repo.setStreaming(tab == AppTab.BED || tab == AppTab.DESK || tab == AppTab.LIVE)
                }

                // BLUETOOTH_CONNECT must be granted before any Bluetooth call (Android 12+)
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { AppContainer.useBluetooth() }
                val connectBluetooth = {
                    if (SppTransport.hasConnectPermission(this@MainActivity)) {
                        AppContainer.useBluetooth()
                    } else {
                        permissionLauncher.launch(
                            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
                        )
                    }
                }
                // Android 17+ (target 37): without "local network access" every Wi-Fi socket to the light is dropped
                val localNetLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { granted -> if (granted) AppContainer.reconnect() }
                LaunchedEffect(Unit) {
                    if (android.os.Build.VERSION.SDK_INT >= 37 &&
                        checkSelfPermission(LOCAL_NETWORK_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) localNetLauncher.launch(LOCAL_NETWORK_PERMISSION)
                }
                val enableBtLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { AppContainer.reconnect() }
                val enableBluetooth = {
                    try {
                        enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    } catch (e: Exception) {
                        repo.logInfo("✗ could not ask to turn Bluetooth on: ${e.message}")
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    }
                }

                // Ask for the permission once by ourselves; after that the red pill offers it
                var askedForPermission by remember { mutableStateOf(false) }
                LaunchedEffect(connState) {
                    val error = connState as? ConnState.Error
                    if (error?.reason == ConnError.NO_PERMISSION && !askedForPermission) {
                        askedForPermission = true
                        connectBluetooth()
                    }
                }

                LaunchedEffect(Unit) {
                    repo.messages.collect { text ->
                        // sliders can fire many failed sends in a row: one snackbar is enough
                        if (snackbarHostState.currentSnackbarData == null) {
                            launch { snackbarHostState.showSnackbar(text) }
                        }
                    }
                }

                val notPaired = (connState as? ConnState.Error)?.takeIf { it.reason == ConnError.NOT_PAIRED }

                Box(modifier = Modifier.fillMaxSize()) {
                    AmbientBackground(bed = bedGlow, deskA = deskA, deskB = deskB)

                    if (!ready) {
                        // saved mode is still loading
                    } else if (mode == null || notPaired != null) {
                        OnboardingScreen(
                            notPairedDetail = notPaired?.detail,
                            isEmulator = isEmulator(),
                            onOpenSettings = { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                            onConnect = connectBluetooth,
                            onDemo = { AppContainer.useDemo() }
                        )
                    } else {
                        AppScaffold(
                            connState = connState,
                            link = info?.kind,
                            currentTab = currentTab,
                            snackbarHostState = snackbarHostState,
                            onTabSelected = { tab -> scope.launch { pagerState.animateScrollToPage(tabs.indexOf(tab)) } },
                            onPillClick = { showDeviceSheet = true },
                            liveSource = if (live) lightState?.live ?: "off" else "off",
                            onStopLive = { scope.launch { repo.send(com.mediakraft.roomlights.protocol.Cmd.liveStop()) } }
                        ) {
                            // swipe left or right to change tabs
                            HorizontalPager(
                                state = pagerState,
                                userScrollEnabled = !swipeLocked,
                                modifier = Modifier.fillMaxSize()
                            ) { page ->
                                Box(modifier = Modifier.fillMaxSize()) {
                                    when (tabs[page]) {
                                        AppTab.BED -> BedScreen()
                                        AppTab.DESK -> DeskScreen(onEditingLayout = { swipeLocked = it })
                                        AppTab.MOOD -> MoodScreen()
                                        AppTab.LIVE -> com.mediakraft.roomlights.ui.live.LiveScreen()
                                        AppTab.LAB -> LabScreen(repo = repo, onUseBluetooth = connectBluetooth)
                                    }
                                }
                            }
                        }
                    }

                    if (showDeviceSheet) {
                        DeviceSheet(
                            lights = remember { AppContainer.pairedLights() },
                            onPickLight = { mac, name -> AppContainer.useLight(mac, name) },
                            connState = connState,
                            info = info,
                            mode = mode,
                            lastError = stats.lastError,
                            onRetry = {
                                if (mode == com.mediakraft.roomlights.data.TransportMode.BLUETOOTH) connectBluetooth()
                                else AppContainer.reconnect()
                            },
                            onGrantPermission = {
                                if (shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT) || !askedForPermission) {
                                    connectBluetooth()
                                } else {
                                    // "Don't ask again": the system dialog no longer appears
                                    startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                            .setData(android.net.Uri.fromParts("package", packageName, null))
                                    )
                                }
                            },
                            onEnableBluetooth = enableBluetooth,
                            onUseBluetooth = connectBluetooth,
                            onUseDemo = { AppContainer.useDemo() },
                            onDismiss = { showDeviceSheet = false }
                        )
                    }
                }
            }
        }
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") ||
            Build.MODEL.contains("Emulator") || Build.MODEL.contains("sdk_gphone") ||
            Build.PRODUCT.contains("sdk")
}
