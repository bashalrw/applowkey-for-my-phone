package com.wifimapper.app.domain.slam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.Pose2D
import com.wifimapper.app.data.model.TrackingFrame
import com.wifimapper.app.data.model.TrackingMode
import com.wifimapper.app.data.model.TrackingStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos
import kotlin.math.sin

class ImuStepTracker(
    context: Context,
    private val strideLengthMeters: Float = 0.72f
) : SpatialTracker, SensorEventListener {

    override val mode: TrackingMode = TrackingMode.IMU_MANUAL_FALLBACK

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var currentPos = Point2D(0f, 0f)
    private var currentYawRad = 0f
    private var initialYawOffset: Float? = null
    private var isRunning = false

    private val _trackingFlow = MutableStateFlow(
        TrackingFrame(
            pose = Pose2D(currentPos, 0f),
            detectedWalls = emptyList(),
            status = TrackingStatus.STOPPED
        )
    )
    override val trackingFlow: StateFlow<TrackingFrame> = _trackingFlow.asStateFlow()

    override fun start() {
        if (isRunning) return
        isRunning = true
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        stepSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        val msg = if (stepSensor != null) {
            "IMU Step Mode (walk or tap Step)"
        } else {
            "Manual Step Mode (tap Step + turn phone)"
        }
        _trackingFlow.value = _trackingFlow.value.copy(
            status = TrackingStatus.TRACKING,
            statusMessage = msg
        )
    }

    override fun stop() {
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
        _trackingFlow.value = _trackingFlow.value.copy(
            status = TrackingStatus.STOPPED,
            statusMessage = "Paused"
        )
    }

    override fun resetOrigin() {
        currentPos = Point2D(0f, 0f)
        initialYawOffset = null
        emitFrame()
    }

    fun manualStepForward(distanceMeters: Float = strideLengthMeters) {
        if (!isRunning) return
        advanceStep(distanceMeters)
    }

    private fun advanceStep(distanceMeters: Float) {
        val nextX = currentPos.x + distanceMeters * cos(currentYawRad)
        val nextY = currentPos.y + distanceMeters * sin(currentYawRad)
        currentPos = Point2D(nextX, nextY)
        emitFrame()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isRunning) return
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                val rawAzimuth = orientationAngles[0]
                val base = initialYawOffset ?: rawAzimuth.also { initialYawOffset = it }
                currentYawRad = rawAzimuth - base
                emitFrame()
            }

            Sensor.TYPE_STEP_DETECTOR -> {
                advanceStep(strideLengthMeters)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun emitFrame() {
        _trackingFlow.value = _trackingFlow.value.copy(
            pose = Pose2D(currentPos, currentYawRad),
            status = TrackingStatus.TRACKING
        )
    }
}
