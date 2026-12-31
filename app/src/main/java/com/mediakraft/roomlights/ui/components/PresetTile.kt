package com.mediakraft.roomlights.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.ui.theme.TileShape

@Composable
fun PresetTile(
    name: String,
    gradientColors: List<Color>,
    isActive: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(72.dp)
            .clip(TileShape)
            .background(Brush.horizontalGradient(gradientColors))
            .then(
                if (isActive) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, TileShape)
                else Modifier
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
        contentAlignment = Alignment.BottomStart
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.labelLarge,
            color = Color.White
        )
    }
}
