package com.wifimapper.app.data.model

import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.math.hypot

@Serializable
data class Point2D(
    val x: Float,
    val y: Float
) {
    fun distanceTo(other: Point2D): Float = hypot(x - other.x, y - other.y)
}

@Serializable
data class WallSegment(
    val id: String = UUID.randomUUID().toString(),
    val start: Point2D,
    val end: Point2D,
    val isManual: Boolean = false
) {
    fun length(): Float = start.distanceTo(end)
}

@Serializable
enum class WifiBand(val label: String) {
    BAND_2_4_GHZ("2.4 GHz"),
    BAND_5_GHZ("5 GHz"),
    BAND_6_GHZ("6 GHz"),
    UNKNOWN("Unknown");

    companion object {
        fun fromFrequencyMhz(freqMhz: Int): WifiBand = when (freqMhz) {
            in 2400..2500 -> BAND_2_4_GHZ
            in 4900..5900 -> BAND_5_GHZ
            in 5925..7125 -> BAND_6_GHZ
            else -> UNKNOWN
        }
    }
}

@Serializable
data class WifiReading(
    val rssiDbm: Int,
    val ssid: String,
    val bssid: String,
    val frequencyMhz: Int,
    val band: WifiBand,
    val linkSpeedMbps: Int,
    val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class WifiSample(
    val id: String = UUID.randomUUID().toString(),
    val position: Point2D,
    val reading: WifiReading
)

@Serializable
enum class PriorityLevel(val weight: Float, val label: String) {
    STANDARD(1.0f, "Standard"),
    HIGH(2.0f, "Priority"),
    CRITICAL(3.0f, "Critical")
}

@Serializable
data class RoomZone(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val center: Point2D,
    val radiusMeters: Float = 2.0f,
    val priority: PriorityLevel = PriorityLevel.HIGH
)

@Serializable
data class SurveyProject(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Home Survey",
    val createdAtMs: Long = System.currentTimeMillis(),
    val walkedPath: List<Point2D> = emptyList(),
    val walls: List<WallSegment> = emptyList(),
    val samples: List<WifiSample> = emptyList(),
    val zones: List<RoomZone> = emptyList(),
    val fixedModemLocation: Point2D? = null
)

enum class TrackingMode {
    ARCORE_SLAM,
    IMU_MANUAL_FALLBACK
}

enum class TrackingStatus {
    STOPPED,
    INITIALIZING,
    TRACKING,
    LOST_TRACKING,
    ERROR
}

data class Pose2D(
    val position: Point2D,
    val yawRadians: Float
)

data class TrackingFrame(
    val pose: Pose2D,
    val detectedWalls: List<WallSegment>,
    val status: TrackingStatus,
    val statusMessage: String? = null
)
