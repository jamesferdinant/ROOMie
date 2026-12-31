package com.mediakraft.roomlights.ui.lab

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mediakraft.roomlights.data.LogEntry
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.ui.theme.MonoFontFamily
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val logTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

@Composable
fun ConsoleTab(
    logEntries: List<LogEntry>,
    helpLines: List<String>,
    onSendCommand: (String) -> Unit,
    onClearLogs: () -> Unit,
    onToggleFrames: (Boolean) -> Unit
) {
    var textInput by remember { mutableStateOf("") }
    var paused by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var framesEnabled by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val quicks = listOf(
                "HELP" to Cmd.help(),
                "PING" to Cmd.ping(),
                "STATE" to Cmd.getState(),
                "CONFIG" to Cmd.getConfig(),
                "INFO" to Cmd.getInfo(),
                "STATUS" to Cmd.status(),
                "MOOD OFF" to Cmd.moodOff()
            )
            quicks.forEach { (label, cmd) ->
                AssistChip(
                    onClick = {
                        if (cmd == Cmd.help()) showHelp = true
                        scope.launch { onSendCommand(cmd) }
                    },
                    label = { Text(label) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val macros = listOf(
                "Movie night" to "BED_BRIGHTNESS 10;BED_COLOR 255 60 20;DESK_COLOR 255 90 30;DESK_BRIGHTNESS 20;DESK_ON",
                "Bedtime" to "DESK_OFF;BED_FADE 10000;BED_BRIGHTNESS 15;BED_COLOR 255 40 0",
                "Wake up" to "BED_FADE 5000;BED_COLOR 255 200 140;BED_BRIGHTNESS 80;BED_ON"
            )
            macros.forEach { (name, cmdSeq) ->
                InputChip(
                    selected = false,
                    onClick = {
                        scope.launch {
                            for (cmd in cmdSeq.split(";")) {
                                onSendCommand(cmd.trim())
                            }
                        }
                    },
                    label = { Text(name) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { paused = !paused }) {
                    Text(if (paused) "▶ Resume" else "⏸ Pause")
                }
                TextButton(onClick = onClearLogs) {
                    Text("🗑 Clear")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Frames", style = MaterialTheme.typography.labelLarge)
                Checkbox(
                    checked = framesEnabled,
                    onCheckedChange = {
                        framesEnabled = it
                        onToggleFrames(it)
                    }
                )
            }
        }

        val displayedLogs = if (paused) logEntries.takeLast(100) else logEntries
        GlassCard(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(displayedLogs) { entry ->
                    val color = when {
                        entry.direction == LogEntry.Direction.INFO && entry.text.startsWith("✗") -> Color(0xFFFF5C6C)
                        entry.direction == LogEntry.Direction.INFO -> Color(0xFF9AA3B2)
                        entry.direction == LogEntry.Direction.SENT -> Color(0xFF5CA8FF)
                        entry.text.startsWith("ACK") || entry.text == "PONG" -> Color(0xFF3DDC97)
                        entry.text.startsWith("ERROR") -> Color(0xFFFF5C6C)
                        entry.text.startsWith("OTA") -> Color(0xFFFFB547)
                        entry.text.startsWith("FRAME") -> Color(0xFFA47CFF)
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    val prefix = when (entry.direction) {
                        LogEntry.Direction.SENT -> "→ "
                        LogEntry.Direction.RECEIVED -> "← "
                        LogEntry.Direction.INFO -> "· "
                    }
                    Text(
                        text = "${logTimeFormat.format(Date(entry.timestamp))} $prefix${entry.text}",
                        fontFamily = MonoFontFamily,
                        fontSize = 12.sp,
                        color = color
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        var errorMsg by remember { mutableStateOf<String?>(null) }
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = textInput,
                    onValueChange = {
                        textInput = it
                        errorMsg = if (it.length > 63) "Too long (max 63)" else null
                    },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Enter command…") },
                    isError = errorMsg != null,
                    singleLine = true
                )
                IconButton(
                    onClick = {
                        if (textInput.isNotEmpty() && textInput.length <= 63) {
                            scope.launch {
                                onSendCommand(textInput)
                                textInput = ""
                            }
                        }
                    }
                ) {
                    Icon(Icons.Default.Send, contentDescription = "Send")
                }
            }
            if (errorMsg != null) {
                Text(text = errorMsg!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }

        if (showHelp) {
            HelpSheet(
                helpLines = helpLines,
                onCommandSelected = { cmd -> textInput = cmd },
                onDismiss = { showHelp = false }
            )
        }
    }
}
