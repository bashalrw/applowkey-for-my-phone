package com.wifimapper.app.domain.optimizer

import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.WallSegment
import com.wifimapper.app.data.model.WifiSample
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

data class RfModelParams(
    val refRssiAt1mDbm: Float = -38.0f,
    val pathLossExponent: Float = 2.6f,
    val wallAttenuationDb: Float = 6.5f,
    val calibratedFromSamples: Int = 0
)

class RfPropagationModel(
    val params: RfModelParams = RfModelParams()
) {
    fun predictRssi(tx: Point2D, rx: Point2D, walls: List<WallSegment>): Float {
        val dist = max(tx.distanceTo(rx), 1.0f)
        val wallCount = countWallIntersections(tx, rx, walls)
        val rssi = params.refRssiAt1mDbm -
            10.0f * params.pathLossExponent * log10(dist) -
            wallCount * params.wallAttenuationDb
        return rssi.coerceIn(-100.0f, -20.0f)
    }

    fun countWallIntersections(a: Point2D, b: Point2D, walls: List<WallSegment>): Int {
        var hits = 0
        for (i in walls.indices) {
            val w = walls[i]
            if (segmentsIntersect(a, b, w.start, w.end)) {
                hits++
            }
        }
        return hits
    }

    private fun segmentsIntersect(p1: Point2D, p2: Point2D, q1: Point2D, q2: Point2D): Boolean {
        if (max(p1.x, p2.x) < min(q1.x, q2.x) || max(q1.x, q2.x) < min(p1.x, p2.x)) return false
        if (max(p1.y, p2.y) < min(q1.y, q2.y) || max(q1.y, q2.y) < min(p1.y, p2.y)) return false

        val d1 = cross(q1, q2, p1)
        val d2 = cross(q1, q2, p2)
        val d3 = cross(p1, p2, q1)
        val d4 = cross(p1, p2, q2)

        return ((d1 > EPS && d2 < -EPS) || (d1 < -EPS && d2 > EPS)) &&
            ((d3 > EPS && d4 < -EPS) || (d3 < -EPS && d4 > EPS))
    }

    private fun cross(a: Point2D, b: Point2D, c: Point2D): Float =
        (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)

    companion object {
        private const val EPS = 1e-4f

        fun calibrate(
            samples: List<WifiSample>,
            walls: List<WallSegment>,
            knownTxLocation: Point2D?
        ): RfPropagationModel {
            if (samples.size < 5) {
                return RfPropagationModel(RfModelParams(calibratedFromSamples = 0))
            }

            val txEstimate = knownTxLocation ?: run {
                val top = samples.sortedByDescending { it.reading.rssiDbm }.take(3)
                Point2D(
                    x = top.map { it.position.x }.average().toFloat(),
                    y = top.map { it.position.y }.average().toFloat()
                )
            }

            val baseModel = RfPropagationModel()
            val x1 = DoubleArray(samples.size)
            val x2 = DoubleArray(samples.size)
            val y = DoubleArray(samples.size)

            var totalWallsCrossed = 0
            for (i in samples.indices) {
                val s = samples[i]
                val d = max(txEstimate.distanceTo(s.position), 1.0f).toDouble()
                val k = baseModel.countWallIntersections(txEstimate, s.position, walls)
                totalWallsCrossed += k
                x1[i] = -10.0 * log10(d)
                x2[i] = -k.toDouble()
                y[i] = s.reading.rssiDbm.toDouble()
            }

            val fitted = if (totalWallsCrossed >= 3) {
                solve3x3LeastSquares(x1, x2, y)
            } else {
                solve2x2LeastSquares(x1, y)?.let { (p0, n) ->
                    Triple(p0, n, 6.5)
                }
            }

            val params = if (fitted != null) {
                RfModelParams(
                    refRssiAt1mDbm = fitted.first.toFloat().coerceIn(-48.0f, -26.0f),
                    pathLossExponent = fitted.second.toFloat().coerceIn(1.8f, 4.0f),
                    wallAttenuationDb = fitted.third.toFloat().coerceIn(3.0f, 14.0f),
                    calibratedFromSamples = samples.size
                )
            } else {
                RfModelParams(calibratedFromSamples = 0)
            }

            return RfPropagationModel(params)
        }

        private fun solve2x2LeastSquares(x1: DoubleArray, y: DoubleArray): Pair<Double, Double>? {
            val n = x1.size.toDouble()
            var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
            for (i in x1.indices) {
                sx += x1[i]; sy += y[i]; sxx += x1[i] * x1[i]; sxy += x1[i] * y[i]
            }
            val det = n * sxx - sx * sx
            if (abs(det) < 1e-6) return null
            val p0 = (sxx * sy - sx * sxy) / det
            val expN = (n * sxy - sx * sy) / det
            return p0 to expN
        }

        private fun solve3x3LeastSquares(
            x1: DoubleArray,
            x2: DoubleArray,
            y: DoubleArray
        ): Triple<Double, Double, Double>? {
            val a = Array(3) { DoubleArray(4) }
            for (i in x1.indices) {
                val r = doubleArrayOf(1.0, x1[i], x2[i])
                for (row in 0..2) {
                    for (col in 0..2) a[row][col] += r[row] * r[col]
                    a[row][3] += r[row] * y[i]
                }
            }
            a[1][1] += 1e-3
            a[2][2] += 1e-3

            for (col in 0..2) {
                var pivot = col
                for (row in col + 1..2) {
                    if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
                }
                if (abs(a[pivot][col]) < 1e-8) return null
                val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp

                val diag = a[col][col]
                for (k in col..3) a[col][k] /= diag
                for (row in 0..2) {
                    if (row == col) continue
                    val factor = a[row][col]
                    for (k in col..3) a[row][k] -= factor * a[col][k]
                }
            }
            return Triple(a[0][3], a[1][3], a[2][3])
        }
    }
}
