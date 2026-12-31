package com.mediakraft.roomlights.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.bluetooth.ConnState

/**
 * The frame around every page: its name and the connection pill on top, the page itself,
 * and the floating tab bar. It has no background of its own, so the room behind shows through.
 */
@Composable
fun AppScaffold(
    connState: ConnState,
    link: String? = null,
    currentTab: AppTab,
    snackbarHostState: SnackbarHostState,
    onTabSelected: (AppTab) -> Unit,
    onPillClick: () -> Unit,
    liveSource: String = "off",
    onStopLive: () -> Unit = {},
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                TopBar(title = currentTab.heading, connState = connState, link = link, onPillClick = onPillClick)
                AnimatedVisibility(visible = liveSource != "off") {
                    LiveBanner(source = liveSource, onStop = onStopLive)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        // what scrolls out of the page melts away at its top and bottom edge
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val top = 18.dp.toPx() / size.height
                            val bottom = 22.dp.toPx() / size.height
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0f to Color.Transparent,
                                    top to Color.Black,
                                    1f - bottom to Color.Black,
                                    1f to Color.Transparent
                                ),
                                blendMode = BlendMode.DstIn
                            )
                        }
                ) {
                    content()
                }
                BottomNav(currentTab = currentTab, onTabSelected = onTabSelected)
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 88.dp)
            )
        }
    }
}

/** Shown while a PC or phone streams to the light: what it is, and a way to take the light back. */
@Composable
private fun LiveBanner(source: String, onStop: () -> Unit) {
    val text = if (source == "music") "Music sync is playing on the light" else "PC screen sync is playing on the light"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
            .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onStop) { Text("Stop") }
    }
}
