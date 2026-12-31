package com.mediakraft.roomlights.ui.components

import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Slider
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

/**
 * 0-100 slider. While dragging it reports at most ~8 values a second (the light takes
 * one short command at a time) and always reports the final value when the finger lifts.
 * Values coming back from the light do not move the thumb during a drag.
 */
@Composable
fun GlowSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit = {}
) {
    var sliderVal by remember { mutableFloatStateOf(value) }
    var dragging by remember { mutableStateOf(false) }
    var lastSentAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(value) { if (!dragging) sliderVal = value }

    ThinSlider(
        value = sliderVal,
        onValueChange = {
            dragging = true
            sliderVal = it
            val now = SystemClock.uptimeMillis()
            if (now - lastSentAt >= 120) {
                lastSentAt = now
                onValueChange(it)
            }
        },
        onValueChangeFinished = {
            dragging = false
            onValueChange(sliderVal)
            onValueChangeFinished()
        },
        valueRange = 0f..100f,
        modifier = Modifier.fillMaxWidth()
    )
}
