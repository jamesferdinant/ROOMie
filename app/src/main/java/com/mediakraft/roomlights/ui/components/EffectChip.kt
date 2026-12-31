package com.mediakraft.roomlights.ui.components

import androidx.compose.material3.*
import androidx.compose.runtime.Composable

@Composable
fun EffectChip(
    label: String,
    isActive: Boolean,
    onClick: () -> Unit
) {
    FilterChip(
        selected = isActive,
        onClick = onClick,
        label = { Text(label) }
    )
}
