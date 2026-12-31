package com.mediakraft.roomlights.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bed
import androidx.compose.material.icons.filled.DesktopMac
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.ui.theme.BorderColor
import com.mediakraft.roomlights.ui.theme.TextSecondary

/** [title] is the short word under the icon, [heading] the name at the top of the page. */
enum class AppTab(val title: String, val heading: String, val icon: ImageVector) {
    BED("Bed", "Bed", Icons.Default.Bed),
    DESK("Desk", "Desk", Icons.Default.DesktopMac),
    MOOD("Mood", "Mood Light", Icons.Default.AutoAwesome),
    LIVE("Live", "Live Sync", Icons.Default.Tv),
    LAB("Lab", "Lab", Icons.Default.Science)
}

/** A capsule of dark glass that floats over the page; the open tab is lit in the accent colour. */
@Composable
fun BottomNav(
    currentTab: AppTab,
    onTabSelected: (AppTab) -> Unit
) {
    Row(
        modifier = Modifier
            .padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 10.dp)
            .fillMaxWidth()
            .clip(CircleShape)
            .background(Color(0xD912141A))
            .border(1.dp, BorderColor, CircleShape)
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppTab.entries.forEach { tab ->
            val selected = currentTab == tab
            val accent = MaterialTheme.colorScheme.primary
            val tint by animateColorAsState(if (selected) accent else TextSecondary, tween(250), label = "tint")
            val fill by animateColorAsState(if (selected) accent.copy(alpha = 0.16f) else Color.Transparent, tween(250), label = "fill")
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(fill)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onTabSelected(tab) }
                    )
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Icon(tab.icon, contentDescription = tab.heading, tint = tint, modifier = Modifier.size(22.dp))
                Text(tab.title, style = MaterialTheme.typography.labelMedium, color = tint)
            }
        }
    }
}
