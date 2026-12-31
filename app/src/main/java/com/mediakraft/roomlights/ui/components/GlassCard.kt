package com.mediakraft.roomlights.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.ui.theme.BorderColor
import com.mediakraft.roomlights.ui.theme.CardShape

/**
 * The panel every screen is built from: smoked glass with a hairline edge, so the light
 * behind the app shows through it.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    colors: CardColors = CardDefaults.cardColors(),
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier,
        shape = CardShape,
        colors = colors,
        border = BorderStroke(1.dp, BorderColor),
        content = content
    )
}

/** The small spaced-out caption above a group of controls ("LAMPS", "COLOUR"). */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
    )
}
