package com.mediakraft.roomlights.ui.lab

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.ui.components.SegmentedTabs
import kotlinx.coroutines.launch

@Composable
fun LabScreen(repo: LightingRepository, onUseBluetooth: () -> Unit) {
    var selectedSubTab by remember { mutableStateOf(0) }
    val subTabs = listOf("Device", "Strips", "Console")
    val logEntries by repo.logEntries.collectAsState()
    val helpLines by repo.helpLines.collectAsState()
    val scope = rememberCoroutineScope()

    Column(modifier = Modifier.fillMaxSize()) {
        // every page brings its own margins, so only the tab bar is inset here
        Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            SegmentedTabs(
                items = subTabs,
                selectedIndex = selectedSubTab,
                onTabSelected = { selectedSubTab = it }
            )
        }

        Box(modifier = Modifier.weight(1f)) {
            when (selectedSubTab) {
                0 -> DeviceTab(repo = repo, onUseBluetooth = onUseBluetooth)
                1 -> StripsTab(repo = repo)
                2 -> ConsoleTab(
                    logEntries = logEntries,
                    helpLines = helpLines,
                    onSendCommand = { cmd -> scope.launch { repo.send(cmd) } },
                    onClearLogs = { repo.clearLogs() },
                    onToggleFrames = { enabled ->
                        repo.logFrames = enabled
                        repo.setStreaming(enabled)
                    }
                )
            }
        }
    }
}
