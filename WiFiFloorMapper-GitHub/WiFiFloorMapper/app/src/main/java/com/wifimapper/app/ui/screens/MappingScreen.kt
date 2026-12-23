package com.wifimapper.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Gradient
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.PriorityLevel
import com.wifimapper.app.data.model.TrackingMode
import com.wifimapper.app.domain.optimizer.HardwareSetup
import com.wifimapper.app.ui.canvas.FloorPlanCanvas
import com.wifimapper.app.ui.viewmodel.CanvasTool
import com.wifimapper.app.ui.viewmodel.FloorPlanViewModel
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MappingScreen(viewModel: FloorPlanViewModel) {
    val state by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingZonePoint by remember { mutableStateOf<Point2D?>(null) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var showLoadDialog by remember { mutableStateOf(false) }

    LaunchedEffect(state.snackbarMessage) {
        state.snackbarMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearSnackbar()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Wi-Fi Floor Mapper", style = MaterialTheme.typography.titleMedium)
                        Text(text = state.statusMessage, style = MaterialTheme.typography.bodySmall)
                    }
                },
                actions = {
                    IconButton(onClick = { showSaveDialog = true }) {
                        Icon(Icons.Default.Save, contentDescription = "Save Survey")
                    }
                    IconButton(onClick = { showLoadDialog = true }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "Load Survey")
                    }
                    IconButton(onClick = { viewModel.clearSurvey() }) {
                        Icon(Icons.Default.Delete, contentDescription = "Clear Floor Plan")
                    }
                }
            )
        },
        floatingActionButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.isScanning && state.trackingMode == TrackingMode.IMU_MANUAL_FALLBACK) {
                    FloatingActionButton(onClick = { viewModel.manualStepForward() }) {
                        Icon(Icons.Default.DirectionsWalk, contentDescription = "Manual Step")
                    }
                }
                FloatingActionButton(onClick = { viewModel.toggleScanning() }) {
                    Icon(
                        imageVector = if (state.isScanning) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = if (state.isScanning) "Stop Scan" else "Start Scan"
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        val wifi = state.liveWifi
                        Text(
                            text = wifi?.let { "${it.ssid} (${it.band.label})" } ?: "No Wi-Fi Connected",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            text = wifi?.let {
                                "${it.rssiDbm} dBm • ${it.linkSpeedMbps} Mbps • ${state.project.samples.size} samples"
                            } ?: "Waiting for signal...",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(
                        onClick = {
                            val next = if (state.trackingMode == TrackingMode.ARCORE_SLAM) {
                                TrackingMode.IMU_MANUAL_FALLBACK
                            } else {
                                TrackingMode.ARCORE_SLAM
                            }
                            viewModel.switchTrackingMode(next)
                        }
                    ) {
                        Text(if (state.trackingMode == TrackingMode.ARCORE_SLAM) "Mode: ARCore" else "Mode: IMU")
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = state.activeTool == CanvasTool.WALK_VIEW,
                    onClick = { viewModel.selectTool(CanvasTool.WALK_VIEW) },
                    label = { Text("Pan") }
                )
                FilterChip(
                    selected = state.activeTool == CanvasTool.ADD_PRIORITY_ZONE,
                    onClick = { viewModel.selectTool(CanvasTool.ADD_PRIORITY_ZONE) },
                    label = { Text("Zone") },
                    leadingIcon = { Icon(Icons.Default.AddLocationAlt, null) }
                )
                FilterChip(
                    selected = state.activeTool == CanvasTool.SET_MODEM_LOCATION,
                    onClick = { viewModel.selectTool(CanvasTool.SET_MODEM_LOCATION) },
                    label = { Text("Modem") },
                    leadingIcon = { Icon(Icons.Default.Router, null) }
                )
                FilterChip(
                    selected = state.activeTool == CanvasTool.DRAW_WALL,
                    onClick = { viewModel.selectTool(CanvasTool.DRAW_WALL) },
                    label = { Text("Wall") },
                    leadingIcon = { Icon(Icons.Default.Timeline, null) }
                )
                FilterChip(
                    selected = state.showHeatmap,
                    onClick = { viewModel.toggleHeatmap() },
                    label = { Text("Heat") },
                    leadingIcon = { Icon(Icons.Default.Gradient, null) }
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                FloorPlanCanvas(
                    project = state.project,
                    userPose = state.userPose,
                    pendingWallStart = state.pendingWallStart,
                    heatmapOverlay = state.activeHeatmap,
                    showHeatmap = state.showHeatmap,
                    recommendedNodes = state.optimizationResult?.nodes.orEmpty(),
                    onWorldTap = { worldPt ->
                        if (state.activeTool == CanvasTool.ADD_PRIORITY_ZONE) {
                            pendingZonePoint = worldPt
                        } else {
                            viewModel.onCanvasTapWorld(worldPt)
                        }
                    }
                )

                if (state.showHeatmap) {
                    HeatmapLegend(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp)
                    )
                }
            }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        HardwareSetup.entries.forEach { setup ->
                            FilterChip(
                                selected = state.selectedSetup == setup,
                                onClick = { viewModel.selectHardwareSetup(setup) },
                                label = { Text(setup.label) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (state.project.fixedModemLocation != null) {
                            FilterChip(
                                selected = state.lockPrimaryToModem,
                                onClick = { viewModel.toggleLockPrimaryToModem() },
                                label = { Text("Lock Modem") }
                            )
                        } else {
                            Spacer(Modifier.size(4.dp))
                        }

                        Button(
                            onClick = { viewModel.runPlacementOptimization() },
                            enabled = !state.isOptimizing
                        ) {
                            if (state.isOptimizing) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.AutoFixHigh, contentDescription = null)
                                Text(" Optimize")
                            }
                        }
                    }

                    state.optimizationResult?.let { result ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "Priority Zones: Min ${result.minPriorityRssiDbm.roundToInt()} dBm • Avg ${result.avgPriorityRssiDbm.roundToInt()} dBm",
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Text(
                                    text = "RF Model: n=${"%.2f".format(result.modelParams.pathLossExponent)}, wall=${"%.1f".format(result.modelParams.wallAttenuationDb)} dB (${result.modelParams.calibratedFromSamples} pts)",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (state.showPredictedHeatmap) "Predicted" else "Measured",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Switch(
                                    checked = state.showPredictedHeatmap,
                                    onCheckedChange = { viewModel.togglePredictedHeatmap(it) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingZonePoint?.let { tapPt ->
        var roomName by remember { mutableStateOf("") }
        var selectedPriority by remember { mutableStateOf(PriorityLevel.HIGH) }

        AlertDialog(
            onDismissRequest = { pendingZonePoint = null },
            title = { Text("Mark Room / Priority Zone") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = roomName,
                        onValueChange = { roomName = it },
                        label = { Text("Room Name (e.g. Home Office)") },
                        singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PriorityLevel.entries.forEach { level ->
                            FilterChip(
                                selected = selectedPriority == level,
                                onClick = { selectedPriority = level },
                                label = { Text(level.label) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.addRoomZone(roomName, tapPt, selectedPriority)
                    pendingZonePoint = null
                }) { Text("Add") }
            },
            dismissButton = {
                TextButton(onClick = { pendingZonePoint = null }) { Text("Cancel") }
            }
        )
    }

    if (showSaveDialog) {
        var name by remember { mutableStateOf(state.project.name) }
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Save Survey JSON") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Survey Name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.saveCurrentSurvey(name)
                    showSaveDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showLoadDialog) {
        AlertDialog(
            onDismissRequest = { showLoadDialog = false },
            title = { Text("Load Saved Survey") },
            text = {
                if (state.savedSurveys.isEmpty()) {
                    Text("No saved floor plans yet.")
                } else {
                    LazyColumn(modifier = Modifier.height(220.dp)) {
                        items(state.savedSurveys) { survey ->
                            TextButton(
                                onClick = {
                                    viewModel.loadSurvey(survey.id)
                                    showLoadDialog = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${survey.name} (${survey.samples.size} samples)")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLoadDialog = false }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun HeatmapLegend(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = Color(0xCC10141A)),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.42f)
                    .height(8.dp)
                    .background(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color(0xFF00E676),
                                Color(0xFFFFD600),
                                Color(0xFFFF1744)
                            )
                        ),
                        shape = RoundedCornerShape(4.dp)
                    )
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(0.42f),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("-50", style = MaterialTheme.typography.labelSmall, color = Color.White)
                Text("-60", style = MaterialTheme.typography.labelSmall, color = Color.White)
                Text("-75 dBm", style = MaterialTheme.typography.labelSmall, color = Color.White)
            }
        }
    }
}
