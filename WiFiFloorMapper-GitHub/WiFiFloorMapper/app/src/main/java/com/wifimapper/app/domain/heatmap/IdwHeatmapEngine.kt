package com.wifimapper.app.domain.heatmap

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.WifiSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

data class HeatmapOverlay(
    val imageBitmap: ImageBitmap,
    val minWorld: Point2D,
    val maxWorld: Point2D,
    val gridWidth: Int,
    val gridHeight: Int,
    val isPredicted: Boolean = false
)

class IdwHeatmapEngine(
    private val power: Float = 2.0f,
    private val epsilonMeters: Float = 0.08f,
    private val targetCellSizeMeters: Float = 0.20f,
    private val maxGridDimension: Int = 220,
    private val paddingMeters: Float = 1.8f,
    private val fadeStartMeters: Float = 2.0f,
    private val maxInfluenceMeters: Float = 3.6f
) {

    suspend fun generateMeasuredHeatmap(
        samples: List<WifiSample>,
        walkedPath: List<Point2D> = emptyList()
    ): HeatmapOverlay? = withContext(Dispatchers.Default) {
        if (samples.isEmpty()) return@withContext null

        val allPoints = buildList(samples.size + walkedPath.size) {
            samples.forEach { add(it.position) }
            addAll(walkedPath)
        }

        val minX = allPoints.minOf { it.x } - paddingMeters
        val maxX = allPoints.maxOf { it.x } + paddingMeters
        val minY = allPoints.minOf { it.y } - paddingMeters
        val maxY = allPoints.maxOf { it.y } + paddingMeters

        val worldWidth = (maxX - minX).coerceAtLeast(1.0f)
        val worldHeight = (maxY - minY).coerceAtLeast(1.0f)

        val cellSize = max(
            targetCellSizeMeters,
            max(worldWidth, worldHeight) / maxGridDimension.toFloat()
        )
        val gridW = ceil(worldWidth / cellSize).toInt().coerceIn(2, maxGridDimension)
        val gridH = ceil(worldHeight / cellSize).toInt().coerceIn(2, maxGridDimension)

        val rssiGrid = FloatArray(gridW * gridH)
        val alphaGrid = FloatArray(gridW * gridH)

        val sx = FloatArray(samples.size) { samples[it].position.x }
        val sy = FloatArray(samples.size) { samples[it].position.y }
        val sr = FloatArray(samples.size) { samples[it].reading.rssiDbm.toFloat() }
        val sampleCount = samples.size

        for (row in 0 until gridH) {
            val wy = minY + (row + 0.5f) * cellSize
            val rowOffset = row * gridW

            for (col in 0 until gridW) {
                val wx = minX + (col + 0.5f) * cellSize

                var weightSum = 0.0f
                var weightedRssi = 0.0f
                var minDist = Float.MAX_VALUE

                for (i in 0 until sampleCount) {
                    val d = hypot(wx - sx[i], wy - sy[i])
                    if (d < minDist) minDist = d
                    if (d > maxInfluenceMeters * 1.5f) continue

                    val w = 1.0f / (d + epsilonMeters).pow(power)
                    weightSum += w
                    weightedRssi += w * sr[i]
                }

                val idx = rowOffset + col
                if (minDist >= maxInfluenceMeters || weightSum <= 0f) {
                    rssiGrid[idx] = -100f
                    alphaGrid[idx] = 0f
                } else {
                    rssiGrid[idx] = weightedRssi / weightSum
                    alphaGrid[idx] = computeSmoothFalloff(minDist)
                }
            }
        }

        renderRssiGrid(
            rssiGrid = rssiGrid,
            alphaGrid = alphaGrid,
            gridW = gridW,
            gridH = gridH,
            minWorld = Point2D(minX, minY),
            maxWorld = Point2D(minX + gridW * cellSize, minY + gridH * cellSize),
            isPredicted = false
        )
    }

    fun renderRssiGrid(
        rssiGrid: FloatArray,
        alphaGrid: FloatArray,
        gridW: Int,
        gridH: Int,
        minWorld: Point2D,
        maxWorld: Point2D,
        isPredicted: Boolean
    ): HeatmapOverlay {
        val pixels = IntArray(gridW * gridH)
        for (i in pixels.indices) {
            val alphaFactor = alphaGrid[i].coerceIn(0f, 1f)
            if (alphaFactor <= 0.005f) {
                pixels[i] = AndroidColor.TRANSPARENT
            } else {
                pixels[i] = rssiToArgb(rssiGrid[i], (alphaFactor * 185f).roundToInt())
            }
        }

        val bitmap = Bitmap.createBitmap(gridW, gridH, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, gridW, 0, 0, gridW, gridH)

        return HeatmapOverlay(
            imageBitmap = bitmap.asImageBitmap(),
            minWorld = minWorld,
            maxWorld = maxWorld,
            gridWidth = gridW,
            gridHeight = gridH,
            isPredicted = isPredicted
        )
    }

    private fun computeSmoothFalloff(dist: Float): Float {
        if (dist <= fadeStartMeters) return 1.0f
        if (dist >= maxInfluenceMeters) return 0.0f
        val t = (dist - fadeStartMeters) / (maxInfluenceMeters - fadeStartMeters)
        return 1.0f - (t * t * (3.0f - 2.0f * t))
    }

    companion object {
        private const val STRONG_DBM = -50f
        private const val MID_DBM = -60f
        private const val WEAK_DBM = -75f

        fun rssiToArgb(rssiDbm: Float, alpha: Int): Int {
            val a = alpha.coerceIn(0, 255)
            val r: Int
            val g: Int
            val b: Int

            when {
                rssiDbm >= STRONG_DBM -> {
                    r = 0; g = 230; b = 118
                }

                rssiDbm >= MID_DBM -> {
                    val t = (STRONG_DBM - rssiDbm) / (STRONG_DBM - MID_DBM)
                    r = lerp(0, 255, t)
                    g = lerp(230, 214, t)
                    b = lerp(118, 0, t)
                }

                rssiDbm >= WEAK_DBM -> {
                    val t = (MID_DBM - rssiDbm) / (MID_DBM - WEAK_DBM)
                    r = 255
                    g = lerp(214, 23, t)
                    b = lerp(0, 68, t)
                }

                else -> {
                    r = 213; g = 0; b = 0
                }
            }
            return AndroidColor.argb(a, r, g, b)
        }

        private fun lerp(start: Int, end: Int, t: Float): Int =
            (start + (end - start) * t.coerceIn(0f, 1f)).roundToInt()
    }
}
