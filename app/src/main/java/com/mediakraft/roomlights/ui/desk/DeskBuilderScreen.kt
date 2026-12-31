package com.mediakraft.roomlights.ui.desk

import com.mediakraft.roomlights.ui.components.GlassCard

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mediakraft.roomlights.data.DeskLayout
import com.mediakraft.roomlights.data.DeskShape
import com.mediakraft.roomlights.data.LayoutGeometry
import com.mediakraft.roomlights.data.MonitorSpec
import com.mediakraft.roomlights.data.PointCm
import com.mediakraft.roomlights.data.ShelfSpec
import com.mediakraft.roomlights.data.StripPath
import com.mediakraft.roomlights.data.Surface
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.ui.components.ConfirmDialog
import com.mediakraft.roomlights.ui.components.IdentifyState
import com.mediakraft.roomlights.ui.theme.Warning

/** The strips of [layout], all on their default paths. */
private fun defaultStrips(layout: DeskLayout) =
    layout.strips.keys.sorted().mapIndexed { i, strip -> strip to layout.defaultPath(i) }.toMap()

private fun surfaceName(surface: Surface) = when (surface) {
    Surface.TOP_BACK_EDGE -> "Table top"
    Surface.TOP_FRONT_EDGE -> "Table top (front edge)"
    Surface.FRONT_UNDERSIDE -> "Under the table"
    Surface.REAR_UNDERSIDE -> "Under the table (rear)"
    Surface.LEFT_EDGE -> "Table left side"
    Surface.RIGHT_EDGE -> "Table right side"
    Surface.MONITOR_BACK -> "Monitor back"
    Surface.SHELF_EDGE -> "Shelf edge"
    Surface.WALL -> "Back wall (fixed height)"
    Surface.LEFT_WALL -> "Left side wall"
    Surface.RIGHT_WALL -> "Right side wall"
    Surface.BACK_PLANE -> "Monitor / back wall"
}

/** The surfaces to pick from; a strip that already sits on an older one keeps it in its list. */
private val PickableSurfaces = listOf(
    Surface.TOP_BACK_EDGE, Surface.FRONT_UNDERSIDE, Surface.LEFT_EDGE, Surface.RIGHT_EDGE,
    Surface.LEFT_WALL, Surface.RIGHT_WALL, Surface.BACK_PLANE
)

private fun shapeName(shape: DeskShape) = when (shape) {
    DeskShape.RECT -> "Rectangle"
    DeskShape.L_LEFT -> "L left"
    DeskShape.L_RIGHT -> "L right"
    DeskShape.CORNER -> "Corner"
}

/** One part of a strip's chain changed; the other parts and the other strips stay as they are. */
private fun DeskLayout.withPart(strip: Int, part: Int, change: (StripPath) -> StripPath): DeskLayout {
    val path = strips[strip] ?: return this
    val parts = path.parts()
    if (part !in parts.indices) return this
    val changed = parts.mapIndexed { i, p -> if (i == part) change(p) else p }
    val first = changed.first()
    return copy(strips = strips + (strip to first.copy(more = changed.drop(1).map { it.copy(more = emptyList()) })))
}

/**
 * Desk builder: set the desk's shape and size, then place each desk strip in the room: tap a strip in the 3D view to
 * select it, drag to move it, or pick its surface (table top, under the table, the table's sides, a side wall) and
 * type where it starts. One data pin can feed several strips in a row: add parts to a strip.
 * Nothing here changes the light itself except [onIdentify] (TEST_STRIP).
 */
@Composable
fun DeskBuilderScreen(
    initial: DeskLayout,
    config: StripConfig,
    onSave: (DeskLayout) -> Unit,
    onIdentify: (stripNumber: Int) -> Unit,
    onClose: () -> Unit
) {
    var layout by remember { mutableStateOf(initial) }
    var saved by remember { mutableStateOf(initial) }
    val dirty = layout != saved

    var selStrip by remember { mutableStateOf<Int?>(initial.strips.keys.minOrNull()) }
    var selPart by remember { mutableIntStateOf(0) }
    var drawing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf(listOf<PointCm>()) }
    val camera = remember { EditorCamera() }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val identify = remember { IdentifyState() }
    identify.Animate()

    val context = LocalContext.current
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            notice = try {
                context.contentResolver.openOutputStream(uri)!!.use { it.write(DeskLayout.toJson(layout).toByteArray()) }
                "Layout exported"
            } catch (e: Exception) {
                "Export failed: ${e.message}"
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val imported = try {
                context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }.let(DeskLayout::fromJson)
            } catch (e: Exception) {
                null
            }
            if (imported != null) {
                layout = imported
                selStrip = imported.strips.keys.minOrNull()
                selPart = 0
                notice = "Layout imported — Save to keep it"
            } else {
                notice = "That file is not a desk layout"
            }
        }
    }

    val currentStrip = selStrip?.takeIf { it in layout.strips }
    val currentPath = currentStrip?.let { layout.strips[it] }
    val parts = currentPath?.parts().orEmpty()
    val partIndex = selPart.coerceIn(0, (parts.size - 1).coerceAtLeast(0))
    val currentPart = parts.getOrNull(partIndex)

    fun finishDrawing() {
        val strip = currentStrip
        if (strip != null && draft.size >= 2) layout = layout.withPart(strip, partIndex) { it.copy(points = draft) }
        drawing = false
        draft = emptyList()
    }

    fun tryClose() {
        when {
            drawing -> { drawing = false; draft = emptyList() }
            dirty -> showDiscardDialog = true
            else -> onClose()
        }
    }
    BackHandler { tryClose() }

    /** Changes the desk and moves strips that are still on the default path along with it. */
    fun resize(transform: (DeskLayout) -> DeskLayout) {
        val untouched = layout.strips == defaultStrips(layout)
        val resized = transform(layout)
        layout = if (untouched) resized.copy(strips = defaultStrips(resized)) else resized
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // ---- top bar ----
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { tryClose() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text("Desk builder", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            Button(
                onClick = {
                    onSave(layout)
                    saved = layout
                    notice = "Saved"
                },
                enabled = dirty && !drawing
            ) { Text("Save") }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(text = { Text("Export JSON") }, onClick = {
                        menuOpen = false
                        exportLauncher.launch("desk-layout.json")
                    })
                    DropdownMenuItem(text = { Text("Import JSON") }, onClick = {
                        menuOpen = false
                        importLauncher.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
                    })
                    DropdownMenuItem(text = { Text("Reset to default") }, onClick = {
                        menuOpen = false
                        layout = DeskLayout.Default
                        selStrip = layout.strips.keys.minOrNull()
                        selPart = 0
                        drawing = false
                        draft = emptyList()
                        camera.view("3D")
                        camera.zoom = 1f
                    })
                }
            }
        }
        notice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
        }

        // ---- the room in 3D ----
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            EditorCamera.VIEWS.forEach { name ->
                FilterChip(selected = false, onClick = { camera.view(name) }, label = { Text(name) })
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF0B0D11))
        ) {
            RoomEditor3D(
                layout = layout,
                config = config,
                camera = camera,
                selStrip = currentStrip,
                selPart = partIndex,
                drawing = drawing,
                draft = draft,
                draftSurface = currentPart?.surface ?: Surface.TOP_BACK_EDGE,
                identify = identify,
                onSelect = { strip, part ->
                    selStrip = strip
                    selPart = part
                },
                onPartPoints = { strip, part, points, _ ->
                    layout = layout.withPart(strip, part) { it.copy(points = points) }
                },
                onAddPoint = { draft = draft + it }
            )

            if (drawing) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0xCC12141A))
                        .padding(8.dp)
                ) {
                    Text(
                        text = if (draft.isEmpty()) "${currentStrip?.let { stripLabel(it, config) }}: tap where LED 0 (the data input end) is"
                        else "Tap each corner of the strip, then Done",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { finishDrawing() }, enabled = draft.size >= 2) { Text("Done") }
                        OutlinedButton(onClick = { draft = draft.dropLast(1) }, enabled = draft.isNotEmpty()) { Text("Undo") }
                        TextButton(onClick = { drawing = false; draft = emptyList() }) { Text("Cancel") }
                    }
                }
            } else {
                Text(
                    "Tap a strip to select · drag it to move · drag empty space to turn · pinch to zoom",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                )
            }
        }

        // ---- controls ----
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.2f)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (layout.strips.isEmpty()) {
                Text(
                    "The light has no desk strips yet. Add one in Lab → Strips.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                layout.strips.keys.sorted().forEach { strip ->
                    FilterChip(
                        selected = strip == currentStrip,
                        onClick = {
                            selStrip = strip
                            selPart = 0
                            drawing = false
                            draft = emptyList()
                        },
                        label = { Text(stripLabel(strip, config)) }
                    )
                }
            }
            if (currentStrip != null && currentPath != null && currentPart != null) {
                val ledCount = config.len.getOrElse(currentStrip - 1) { 0 }
                StripEditorCard(
                    label = stripLabel(currentStrip, config),
                    layout = layout,
                    path = currentPath,
                    partIndex = partIndex,
                    ledCount = ledCount,
                    isDrawing = drawing,
                    onPart = { selPart = it; drawing = false; draft = emptyList() },
                    onAddPart = {
                        val last = currentPath.parts().last().surface
                        val surface = if (last == Surface.TOP_BACK_EDGE) Surface.FRONT_UNDERSIDE else Surface.TOP_BACK_EDGE
                        val points = LayoutGeometry.presets(layout, surface).first().second
                        layout = layout.copy(
                            strips = layout.strips + (currentStrip to currentPath.copy(more = currentPath.more + StripPath(surface, points)))
                        )
                        selPart = currentPath.parts().size
                        drawing = false
                    },
                    onRemovePart = {
                        val all = currentPath.parts()
                        if (all.size > 1) {
                            val rest = all.filterIndexed { i, _ -> i != partIndex }
                            layout = layout.copy(
                                strips = layout.strips + (currentStrip to rest.first().copy(more = rest.drop(1)))
                            )
                            selPart = (partIndex - 1).coerceAtLeast(0)
                            drawing = false
                        }
                    },
                    onCount = { v -> layout = layout.withPart(currentStrip, partIndex) { it.copy(count = v) } },
                    onSurface = { surface ->
                        if (surface != currentPart.surface) {
                            val points = LayoutGeometry.presets(layout, surface).first().second
                            layout = layout.withPart(currentStrip, partIndex) { it.copy(surface = surface, points = points) }
                        }
                    },
                    onPreset = { points -> layout = layout.withPart(currentStrip, partIndex) { it.copy(points = points) } },
                    onPosition = { a, b ->
                        val first = currentPart.points.firstOrNull()
                        if (first != null) {
                            val moved = LayoutGeometry.translated(layout, currentPart, currentPart.points, a - first.x, b - first.y)
                            layout = layout.withPart(currentStrip, partIndex) { it.copy(points = moved) }
                        }
                    },
                    onDraw = {
                        drawing = true
                        draft = emptyList()
                    },
                    onFlip = { layout = layout.withPart(currentStrip, partIndex) { it.copy(flipped = !it.flipped) } },
                    onIdentify = {
                        identify.start(currentStrip)
                        onIdentify(currentStrip)
                    }
                )
            }

            Text("Desk and room", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DeskShape.entries.forEach { shape ->
                    FilterChip(
                        selected = layout.shape == shape,
                        onClick = {
                            layout = layout.copy(
                                shape = shape,
                                lReturnLengthCm = if (shape == DeskShape.RECT) null else layout.lReturnLengthCm ?: DeskLayout.DEFAULT_RETURN_LENGTH_CM,
                                lReturnDepthCm = if (shape == DeskShape.RECT) null else layout.lReturnDepthCm ?: DeskLayout.DEFAULT_RETURN_DEPTH_CM
                            )
                        },
                        label = { Text(shapeName(shape)) }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CmField("Width", layout.widthCm, 20f..600f, Modifier.weight(1f)) { v -> resize { it.copy(widthCm = v) } }
                CmField("Depth", layout.depthCm, 20f..400f, Modifier.weight(1f)) { v -> resize { it.copy(depthCm = v) } }
                CmField("Height", layout.heightCm, 20f..200f, Modifier.weight(1f)) { v -> layout = layout.copy(heightCm = v) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CmField("Wall gap (sides)", layout.wallGapCm, 0f..300f, Modifier.weight(1f)) { v -> layout = layout.copy(wallGapCm = v) }
                CmField("Wall height", layout.wallHeightCm, 50f..400f, Modifier.weight(1f)) { v -> layout = layout.copy(wallHeightCm = v) }
            }
            if (layout.shape != DeskShape.RECT) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CmField("Return length", layout.returnLengthCm, 30f..500f, Modifier.weight(1f)) { v ->
                        layout = layout.copy(lReturnLengthCm = v)
                    }
                    CmField("Return depth", layout.returnDepthCm, 10f..300f, Modifier.weight(1f)) { v ->
                        layout = layout.copy(lReturnDepthCm = v)
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = layout.monitor != null,
                    onClick = {
                        layout = layout.copy(
                            monitor = if (layout.monitor == null) MonitorSpec(xCm = (layout.widthCm - 60f).coerceAtLeast(0f) / 2f) else null
                        )
                    },
                    label = { Text(if (layout.monitor == null) "+ Monitor" else "Monitor") }
                )
                FilterChip(
                    selected = layout.shelf != null,
                    onClick = {
                        layout = layout.copy(
                            shelf = if (layout.shelf == null) ShelfSpec(xCm = (layout.widthCm - 80f).coerceAtLeast(0f) / 2f) else null
                        )
                    },
                    label = { Text(if (layout.shelf == null) "+ Shelf" else "Shelf") }
                )
            }
            layout.monitor?.let { monitor ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CmField("Monitor width", monitor.widthCm, 10f..300f, Modifier.weight(1f)) { v -> layout = layout.copy(monitor = monitor.copy(widthCm = v)) }
                    CmField("Monitor height", monitor.heightCm, 10f..150f, Modifier.weight(1f)) { v -> layout = layout.copy(monitor = monitor.copy(heightCm = v)) }
                    CmField("From left", monitor.xCm, 0f..600f, Modifier.weight(1f)) { v -> layout = layout.copy(monitor = monitor.copy(xCm = v)) }
                }
            }
            layout.shelf?.let { shelf ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CmField("Shelf width", shelf.widthCm, 10f..600f, Modifier.weight(1f)) { v -> layout = layout.copy(shelf = shelf.copy(widthCm = v)) }
                    CmField("Above desk", shelf.heightCm, 5f..150f, Modifier.weight(1f)) { v -> layout = layout.copy(shelf = shelf.copy(heightCm = v)) }
                    CmField("From left", shelf.xCm, 0f..600f, Modifier.weight(1f)) { v -> layout = layout.copy(shelf = shelf.copy(xCm = v)) }
                }
            }
        }
    }

    if (showDiscardDialog) {
        ConfirmDialog(
            title = "Discard changes?",
            text = "The desk layout has unsaved changes.",
            onConfirm = {
                showDiscardDialog = false
                onClose()
            },
            onDismiss = { showDiscardDialog = false }
        )
    }
}

@Composable
private fun CmField(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    onValue: (Float) -> Unit
) {
    fun format(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else String.format(java.util.Locale.US, "%.1f", v)
    var text by remember(value) { mutableStateOf(format(value)) }
    val parsed = text.replace(',', '.').toFloatOrNull()
    OutlinedTextField(
        value = text,
        onValueChange = { input ->
            text = input
            val v = input.replace(',', '.').toFloatOrNull()
            if (v != null && v in range && v != value) onValue(v)
        },
        label = { Text(label, maxLines = 1) },
        suffix = { Text("cm") },
        isError = parsed == null || parsed !in range,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier
    )
}

/** Everything about the selected strip: its parts (a chain on one data pin), where each sits, and how many LEDs. */
@Composable
private fun StripEditorCard(
    label: String,
    layout: DeskLayout,
    path: StripPath,
    partIndex: Int,
    ledCount: Int,
    isDrawing: Boolean,
    onPart: (Int) -> Unit,
    onAddPart: () -> Unit,
    onRemovePart: () -> Unit,
    onCount: (Int) -> Unit,
    onSurface: (Surface) -> Unit,
    onPreset: (List<PointCm>) -> Unit,
    onPosition: (Float, Float) -> Unit,
    onDraw: () -> Unit,
    onFlip: () -> Unit,
    onIdentify: () -> Unit
) {
    val parts = path.parts()
    val part = parts[partIndex]
    var surfaceMenu by remember { mutableStateOf(false) }
    var presetMenu by remember { mutableStateOf(false) }
    val counts = LayoutGeometry.splitCounts(path, ledCount)
    val lengthCm = parts.sumOf { LayoutGeometry.pathLengthCm(it.points).toDouble() }.toFloat()
    val isLast = partIndex >= parts.lastIndex

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            when {
                ledCount == 0 -> Text("Disabled (0 LEDs)", style = MaterialTheme.typography.bodySmall)
                else -> {
                    Text(LayoutGeometry.stripInfo(ledCount, lengthCm), style = MaterialTheme.typography.bodyMedium)
                    val density = LayoutGeometry.density(ledCount, lengthCm)
                    if (density != null && LayoutGeometry.isUnusualDensity(density)) {
                        Text(
                            "⚠ Not close to a 30, 60 or 144 LED/m strip — check the path or the LED count",
                            style = MaterialTheme.typography.bodySmall,
                            color = Warning
                        )
                    }
                }
            }

            // the chain: one data pin, several strips one after the other
            Text("Chain: one data pin, several strips", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                parts.indices.forEach { i ->
                    FilterChip(selected = i == partIndex, onClick = { onPart(i) }, label = { Text("Part ${i + 1}") })
                }
                OutlinedButton(onClick = onAddPart, enabled = !isDrawing) { Text("+ Part") }
                OutlinedButton(onClick = onRemovePart, enabled = !isDrawing && parts.size > 1) { Text("− Part") }
            }
            if (parts.size > 1) {
                if (isLast) {
                    Text("Part ${partIndex + 1} has the rest: ${counts.getOrElse(partIndex) { 0 }} LEDs", style = MaterialTheme.typography.bodySmall)
                } else {
                    CmCountField(counts.getOrElse(partIndex) { 0 }, ledCount, onCount)
                }
            }

            // where it sits
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    OutlinedButton(onClick = { surfaceMenu = true }) { Text(surfaceName(part.surface) + " ▾") }
                    DropdownMenu(expanded = surfaceMenu, onDismissRequest = { surfaceMenu = false }) {
                        (PickableSurfaces + part.surface).distinct().forEach { surface ->
                            DropdownMenuItem(text = { Text(surfaceName(surface)) }, onClick = {
                                surfaceMenu = false
                                onSurface(surface)
                            })
                        }
                    }
                }
                Box {
                    OutlinedButton(onClick = { presetMenu = true }) { Text("Place ▾") }
                    DropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                        LayoutGeometry.presets(layout, part.surface).forEach { (name, points) ->
                            DropdownMenuItem(text = { Text(name) }, onClick = {
                                presetMenu = false
                                onPreset(points)
                            })
                        }
                    }
                }
            }
            val first = part.points.firstOrNull()
            if (first != null) {
                val wall = part.surface == Surface.LEFT_WALL || part.surface == Surface.RIGHT_WALL
                val plane = part.surface == Surface.BACK_PLANE
                val aName = if (wall) "Depth" else "Across"
                val bName = if (wall || plane) "Height" else "Depth"
                Text("Start of this part", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CmField(aName, first.x, -500f..900f, Modifier.weight(1f)) { v -> onPosition(v, first.y) }
                    CmField(bName, first.y, -500f..900f, Modifier.weight(1f)) { v -> onPosition(first.x, v) }
                }
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = onDraw, enabled = !isDrawing) { Text(if (isDrawing) "Drawing…" else "Draw path") }
                OutlinedButton(onClick = onFlip, enabled = !isDrawing) { Text("Flip direction") }
                OutlinedButton(onClick = onIdentify, enabled = ledCount > 0 && !isDrawing) { Text("Identify") }
            }
        }
    }
}

@Composable
private fun CmCountField(value: Int, total: Int, onValue: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    val parsed = text.toIntOrNull()
    OutlinedTextField(
        value = text,
        onValueChange = { input ->
            text = input
            val v = input.toIntOrNull()
            if (v != null && v in 1 until total.coerceAtLeast(2) && v != value) onValue(v)
        },
        label = { Text("LEDs on this part") },
        isError = parsed == null || parsed !in 1 until total.coerceAtLeast(2),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth()
    )
}
