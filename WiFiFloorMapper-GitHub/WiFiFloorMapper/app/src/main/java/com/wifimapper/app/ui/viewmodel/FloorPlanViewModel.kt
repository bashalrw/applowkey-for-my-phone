package com.wifimapper.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.Pose2D
import com.wifimapper.app.data.model.PriorityLevel
import com.wifimapper.app.data.model.RoomZone
import com.wifimapper.app.data.model.SurveyProject
import com.wifimapper.app.data.model.TrackingMode
import com.wifimapper.app.data.model.TrackingStatus
import com.wifimapper.app.data.model.WallSegment
import com.wifimapper.app.data.model.WifiReading
import com.wifimapper.app.data.model.WifiSample
import com.wifimapper.app.data.repository.SurveyStorageRepository
import com.wifimapper.app.domain.heatmap.HeatmapOverlay
import com.wifimapper.app.domain.heatmap.IdwHeatmapEngine
import com.wifimapper.app.domain.optimizer.HardwareSetup
import com.wifimapper.app.domain.optimizer.OptimizationResult
import com.wifimapper.app.domain.optimizer.RouterPlacementOptimizer
import com.wifimapper.app.domain.slam.ArCoreSlamTracker
import com.wifimapper.app.domain.slam.ImuStepTracker
import com.wifimapper.app.domain.slam.SpatialTracker
import com.wifimapper.app.domain.wifi.WifiSignalMonitor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CanvasTool {
    WALK_VIEW,
    ADD_PRIORITY_ZONE,
    SET_MODEM_LOCATION,
    DRAW_WALL
}

data class FloorPlanUiState(
    val project: SurveyProject = SurveyProject(),
    val userPose: Pose2D = Pose2D(Point2D(0f, 0f), 0f),
    val trackingMode: TrackingMode = TrackingMode.ARCORE_SLAM,
    val arCoreAvailable: Boolean = false,
    val trackingStatus: TrackingStatus = TrackingStatus.STOPPED,
    val statusMessage: String = "Ready to map",
    val isScanning: Boolean = false,
    val liveWifi: WifiReading? = null,
    val activeTool: CanvasTool = CanvasTool.WALK_VIEW,
    val pendingWallStart: Point2D? = null,
    val savedSurveys: List<SurveyProject> = emptyList(),
    val snackbarMessage: String? = null,
    val showHeatmap: Boolean = true,
    val measuredHeatmap: HeatmapOverlay? = null,
    val selectedSetup: HardwareSetup = HardwareSetup.SINGLE_ROUTER,
    val lockPrimaryToModem: Boolean = true,
    val isOptimizing: Boolean = false,
    val optimizationResult: OptimizationResult? = null,
    val showPredictedHeatmap: Boolean = false
) {
    val activeHeatmap: HeatmapOverlay?
        get() = if (showPredictedHeatmap && optimizationResult?.predictedHeatmap != null) {
            optimizationResult.predictedHeatmap
        } else {
            measuredHeatmap
        }
}

class FloorPlanViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = SurveyStorageRepository(application)
    private val wifiMonitor = WifiSignalMonitor(application)
    private val heatmapEngine = IdwHeatmapEngine()
    private val optimizer = RouterPlacementOptimizer(heatmapEngine)

    private val arSupported = ArCoreSlamTracker.isArCoreSupported(application)
    private var activeTracker: SpatialTracker = createTracker(
        if (arSupported) TrackingMode.ARCORE_SLAM else TrackingMode.IMU_MANUAL_FALLBACK
    )

    private val _uiState = MutableStateFlow(
        FloorPlanUiState(
            trackingMode = activeTracker.mode,
            arCoreAvailable = arSupported
        )
    )
    val uiState: StateFlow<FloorPlanUiState> = _uiState.asStateFlow()

    private var trackerCollectJob: Job? = null
    private var wifiCollectJob: Job? = null
    private var heatmapJob: Job? = null
    private var optimizeJob: Job? = null

    private var lastPathPoint: Point2D? = null
    private var lastSamplePoint: Point2D? = null
    private var lastSampleTimeMs: Long = 0L
    private var lastHeatmapSampleCount = -1

    companion object {
        private const val PATH_STEP_METERS = 0.20f
        private const val WIFI_SAMPLE_DISTANCE_METERS = 0.45f
        private const val WIFI_SAMPLE_INTERVAL_MS = 2000L
    }

    init {
        refreshSavedSurveys()
    }

    private fun createTracker(mode: TrackingMode): SpatialTracker {
        val ctx = getApplication<Application>()
        return when (mode) {
            TrackingMode.ARCORE_SLAM -> ArCoreSlamTracker(ctx)
            TrackingMode.IMU_MANUAL_FALLBACK -> ImuStepTracker(ctx)
        }
    }

    fun switchTrackingMode(mode: TrackingMode) {
        if (mode == TrackingMode.ARCORE_SLAM && !arSupported) {
            postMessage("ARCore is not supported on this device.")
            return
        }
        val wasScanning = _uiState.value.isScanning
        if (wasScanning) stopScanning()
        activeTracker = createTracker(mode)
        _uiState.update { it.copy(trackingMode = mode, statusMessage = "Switched to ${mode.name}") }
        if (wasScanning) startScanning()
    }

    fun toggleScanning() {
        if (_uiState.value.isScanning) stopScanning() else startScanning()
    }

    fun startScanning() {
        if (_uiState.value.isScanning) return
        wifiMonitor.start()
        activeTracker.start()

        _uiState.update { it.copy(isScanning = true) }

        wifiCollectJob?.cancel()
        wifiCollectJob = viewModelScope.launch {
            wifiMonitor.latestReading.collect { reading ->
                _uiState.update { it.copy(liveWifi = reading) }
            }
        }

        trackerCollectJob?.cancel()
        trackerCollectJob = viewModelScope.launch {
            activeTracker.trackingFlow.collect { frame ->
                handleTrackingFrame(
                    pose = frame.pose,
                    arWalls = frame.detectedWalls,
                    status = frame.status,
                    message = frame.statusMessage
                )
            }
        }
    }

    fun stopScanning() {
        trackerCollectJob?.cancel()
        wifiCollectJob?.cancel()
        activeTracker.stop()
        wifiMonitor.stop()
        _uiState.update {
            it.copy(
                isScanning = false,
                trackingStatus = TrackingStatus.STOPPED,
                statusMessage = "Scan paused"
            )
        }
    }

    fun manualStepForward() {
        (activeTracker as? ImuStepTracker)?.manualStepForward()
    }

    private fun handleTrackingFrame(
        pose: Pose2D,
        arWalls: List<WallSegment>,
        status: TrackingStatus,
        message: String?
    ) {
        val pos = pose.position
        val now = System.currentTimeMillis()

        if (status == TrackingStatus.ERROR && activeTracker.mode == TrackingMode.ARCORE_SLAM) {
            stopScanning()
            activeTracker = createTracker(TrackingMode.IMU_MANUAL_FALLBACK)
            _uiState.update {
                it.copy(
                    trackingMode = TrackingMode.IMU_MANUAL_FALLBACK,
                    snackbarMessage = "ARCore unavailable; switched to IMU/Manual Step Mode."
                )
            }
            startScanning()
            return
        }

        _uiState.update { state ->
            var updatedProject = state.project

            if (status == TrackingStatus.TRACKING) {
                val prevPath = lastPathPoint
                if (prevPath == null || prevPath.distanceTo(pos) >= PATH_STEP_METERS) {
                    lastPathPoint = pos
                    updatedProject = updatedProject.copy(
                        walkedPath = updatedProject.walkedPath + pos
                    )
                }

                if (arWalls.isNotEmpty()) {
                    val manualWalls = updatedProject.walls.filter { it.isManual }
                    updatedProject = updatedProject.copy(walls = manualWalls + arWalls)
                }

                val prevSample = lastSamplePoint
                val shouldSample = prevSample == null ||
                    prevSample.distanceTo(pos) >= WIFI_SAMPLE_DISTANCE_METERS ||
                    (now - lastSampleTimeMs) >= WIFI_SAMPLE_INTERVAL_MS

                if (shouldSample) {
                    val reading = wifiMonitor.pollCurrentReading() ?: state.liveWifi
                    if (reading != null) {
                        lastSamplePoint = pos
                        lastSampleTimeMs = now
                        updatedProject = updatedProject.copy(
                            samples = updatedProject.samples + WifiSample(
                                position = pos,
                                reading = reading
                            )
                        )
                    }
                }
            }

            state.copy(
                project = updatedProject,
                userPose = pose,
                trackingStatus = status,
                statusMessage = message ?: state.statusMessage
            )
        }

        if (_uiState.value.project.samples.size != lastHeatmapSampleCount) {
            requestHeatmapRefresh()
        }
    }

    fun toggleHeatmap() {
        val next = !_uiState.value.showHeatmap
        _uiState.update { it.copy(showHeatmap = next) }
        if (next) requestHeatmapRefresh(force = true)
    }

    fun requestHeatmapRefresh(force: Boolean = false) {
        val state = _uiState.value
        if (!state.showHeatmap) return
        val samples = state.project.samples
        if (!force && samples.size == lastHeatmapSampleCount) return

        lastHeatmapSampleCount = samples.size
        heatmapJob?.cancel()
        heatmapJob = viewModelScope.launch {
            val overlay = heatmapEngine.generateMeasuredHeatmap(
                samples = samples,
                walkedPath = state.project.walkedPath
            )
            _uiState.update { it.copy(measuredHeatmap = overlay) }
        }
    }

    fun selectHardwareSetup(setup: HardwareSetup) {
        _uiState.update { it.copy(selectedSetup = setup) }
    }

    fun toggleLockPrimaryToModem() {
        _uiState.update { it.copy(lockPrimaryToModem = !it.lockPrimaryToModem) }
    }

    fun togglePredictedHeatmap(showPredicted: Boolean) {
        _uiState.update { it.copy(showPredictedHeatmap = showPredicted, showHeatmap = true) }
    }

    fun runPlacementOptimization() {
        val state = _uiState.value
        if (state.project.walkedPath.isEmpty() && state.project.samples.isEmpty()) {
            postMessage("Walk and map at least one room before optimizing.")
            return
        }

        optimizeJob?.cancel()
        optimizeJob = viewModelScope.launch {
            _uiState.update { it.copy(isOptimizing = true) }
            val result = optimizer.optimize(
                project = state.project,
                setup = state.selectedSetup,
                lockPrimaryToModem = state.lockPrimaryToModem
            )
            if (result != null) {
                _uiState.update {
                    it.copy(
                        isOptimizing = false,
                        optimizationResult = result,
                        showHeatmap = true,
                        showPredictedHeatmap = true,
                        snackbarMessage = "Optimized ${result.setup.label}: min ${result.minPriorityRssiDbm.toInt()} dBm"
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isOptimizing = false,
                        snackbarMessage = "Not enough mapped floor data to optimize."
                    )
                }
            }
        }
    }

    fun selectTool(tool: CanvasTool) {
        _uiState.update { it.copy(activeTool = tool, pendingWallStart = null) }
    }

    fun onCanvasTapWorld(worldPoint: Point2D) {
        when (_uiState.value.activeTool) {
            CanvasTool.WALK_VIEW -> Unit

            CanvasTool.SET_MODEM_LOCATION -> {
                _uiState.update { state ->
                    state.copy(
                        project = state.project.copy(fixedModemLocation = worldPoint),
                        activeTool = CanvasTool.WALK_VIEW,
                        snackbarMessage = "Fixed modem location set."
                    )
                }
            }

            CanvasTool.DRAW_WALL -> {
                val start = _uiState.value.pendingWallStart
                if (start == null) {
                    _uiState.update { it.copy(pendingWallStart = worldPoint) }
                } else {
                    val wall = WallSegment(start = start, end = worldPoint, isManual = true)
                    _uiState.update { state ->
                        state.copy(
                            project = state.project.copy(walls = state.project.walls + wall),
                            pendingWallStart = null
                        )
                    }
                }
            }

            CanvasTool.ADD_PRIORITY_ZONE -> Unit
        }
    }

    fun addRoomZone(name: String, center: Point2D, priority: PriorityLevel) {
        val zone = RoomZone(
            name = name.ifBlank { "Room ${_uiState.value.project.zones.size + 1}" },
            center = center,
            priority = priority
        )
        _uiState.update { state ->
            state.copy(
                project = state.project.copy(zones = state.project.zones + zone),
                activeTool = CanvasTool.WALK_VIEW,
                snackbarMessage = "Added ${zone.name} (${priority.label})"
            )
        }
    }

    fun clearSurvey() {
        activeTracker.resetOrigin()
        lastPathPoint = null
        lastSamplePoint = null
        lastSampleTimeMs = 0L
        lastHeatmapSampleCount = -1
        _uiState.update {
            it.copy(
                project = SurveyProject(),
                userPose = Pose2D(Point2D(0f, 0f), 0f),
                pendingWallStart = null,
                measuredHeatmap = null,
                optimizationResult = null,
                showPredictedHeatmap = false,
                snackbarMessage = "Floor plan cleared."
            )
        }
    }

    fun saveCurrentSurvey(name: String) {
        viewModelScope.launch {
            val updated = _uiState.value.project.copy(
                name = name.ifBlank { "Home Survey" }
            )
            repository.saveSurvey(updated)
                .onSuccess {
                    _uiState.update { it.copy(project = updated, snackbarMessage = "Saved '${updated.name}'") }
                    refreshSavedSurveys()
                }
                .onFailure { e ->
                    postMessage("Save failed: ${e.localizedMessage}")
                }
        }
    }

    fun loadSurvey(projectId: String) {
        viewModelScope.launch {
            stopScanning()
            repository.loadSurvey(projectId)
                .onSuccess { loaded ->
                    lastPathPoint = loaded.walkedPath.lastOrNull()
                    lastSamplePoint = loaded.samples.lastOrNull()?.position
                    _uiState.update {
                        it.copy(
                            project = loaded,
                            optimizationResult = null,
                            showPredictedHeatmap = false,
                            snackbarMessage = "Loaded '${loaded.name}'"
                        )
                    }
                    requestHeatmapRefresh(force = true)
                }
                .onFailure { e ->
                    postMessage("Load failed: ${e.localizedMessage}")
                }
        }
    }

    private fun refreshSavedSurveys() {
        viewModelScope.launch {
            val list = repository.listSurveys()
            _uiState.update { it.copy(savedSurveys = list) }
        }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    private fun postMessage(msg: String) {
        _uiState.update { it.copy(snackbarMessage = msg) }
    }

    override fun onCleared() {
        super.onCleared()
        stopScanning()
    }
}
