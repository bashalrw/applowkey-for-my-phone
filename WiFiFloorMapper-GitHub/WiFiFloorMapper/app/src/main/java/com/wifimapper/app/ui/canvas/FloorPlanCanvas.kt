package com.wifimapper.app.ui.canvas

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.Pose2D
import com.wifimapper.app.data.model.PriorityLevel
import com.wifimapper.app.data.model.SurveyProject
import com.wifimapper.app.domain.heatmap.HeatmapOverlay
import com.wifimapper.app.domain.optimizer.NodeRole
import com.wifimapper.app.domain.optimizer.RecommendedNode
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun FloorPlanCanvas(
    project: SurveyProject,
    userPose: Pose2D,
    pendingWallStart: Point2D?,
    heatmapOverlay: HeatmapOverlay?,
    showHeatmap: Boolean,
    recommendedNodes: List<RecommendedNode> = emptyList(),
    onWorldTap: (Point2D) -> Unit,
    modifier: Modifier = Modifier
) {
    var scalePxPerMeter by remember { mutableFloatStateOf(70f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var canvasCenter by remember { mutableStateOf(Offset.Zero) }

    fun worldToScreen(pt: Point2D): Offset = Offset(
        x = canvasCenter.x + panOffset.x + pt.x * scalePxPerMeter,
        y = canvasCenter.y + panOffset.y + pt.y * scalePxPerMeter
    )

    fun screenToWorld(screen: Offset): Point2D = Point2D(
        x = (screen.x - canvasCenter.x - panOffset.x) / scalePxPerMeter,
        y = (screen.y - canvasCenter.y - panOffset.y) / scalePxPerMeter
    )

    val labelPaint = remember {
        Paint().apply {
            isAntiAlias = true
            color = android.graphics.Color.WHITE
            textSize = 30f
            textAlign = Paint.Align.CENTER
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF10141A))
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scalePxPerMeter = (scalePxPerMeter * zoom).coerceIn(25f, 220f)
                    panOffset += pan
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { tapOffset ->
                    onWorldTap(screenToWorld(tapOffset))
                }
            }
    ) {
        canvasCenter = Offset(size.width / 2f, size.height / 2f)

        // 1. Metric 1m background grid
        val minWorldX = floor((-canvasCenter.x - panOffset.x) / scalePxPerMeter).toInt()
        val maxWorldX = ceil((size.width - canvasCenter.x - panOffset.x) / scalePxPerMeter).toInt()
        val minWorldY = floor((-canvasCenter.y - panOffset.y) / scalePxPerMeter).toInt()
        val maxWorldY = ceil((size.height - canvasCenter.y - panOffset.y) / scalePxPerMeter).toInt()

        val gridColor = Color(0xFF1E2630)
        for (gx in minWorldX..maxWorldX) {
            val sx = canvasCenter.x + panOffset.x + gx * scalePxPerMeter
            drawLine(gridColor, Offset(sx, 0f), Offset(sx, size.height), strokeWidth = 1.5f)
        }
        for (gy in minWorldY..maxWorldY) {
            val sy = canvasCenter.y + panOffset.y + gy * scalePxPerMeter
            drawLine(gridColor, Offset(0f, sy), Offset(size.width, sy), strokeWidth = 1.5f)
        }

        // 1.5. Smooth IDW / Predicted Wi-Fi Heatmap Overlay
        if (showHeatmap && heatmapOverlay != null) {
            val topLeft = worldToScreen(heatmapOverlay.minWorld)
            val bottomRight = worldToScreen(heatmapOverlay.maxWorld)
            val dstWidth = (bottomRight.x - topLeft.x).roundToInt().coerceAtLeast(1)
            val dstHeight = (bottomRight.y - topLeft.y).roundToInt().coerceAtLeast(1)

            drawImage(
                image = heatmapOverlay.imageBitmap,
                dstOffset = IntOffset(topLeft.x.roundToInt(), topLeft.y.roundToInt()),
                dstSize = IntSize(dstWidth, dstHeight),
                alpha = 0.72f,
                filterQuality = FilterQuality.High
            )
        }

        // 2. Priority Zones
        project.zones.forEach { zone ->
            val centerPx = worldToScreen(zone.center)
            val radiusPx = zone.radiusMeters * scalePxPerMeter
            val zoneColor = when (zone.priority) {
                PriorityLevel.CRITICAL -> Color(0xFFEF5350)
                PriorityLevel.HIGH -> Color(0xFF42A5F5)
                PriorityLevel.STANDARD -> Color(0xFF78909C)
            }
            drawCircle(color = zoneColor.copy(alpha = 0.16f), radius = radiusPx, center = centerPx)
            drawCircle(
                color = zoneColor.copy(alpha = 0.8f),
                radius = radiusPx,
                center = centerPx,
                style = Stroke(width = 3f)
            )
            drawContext.canvas.nativeCanvas.drawText(
                "${zone.name} (${zone.priority.label})",
                centerPx.x,
                centerPx.y - radiusPx - 10f,
                labelPaint
            )
        }

        // 3. Walked trajectory
        if (project.walkedPath.size >= 2) {
            val path = Path().apply {
                val first = worldToScreen(project.walkedPath.first())
                moveTo(first.x, first.y)
                for (i in 1 until project.walkedPath.size) {
                    val p = worldToScreen(project.walkedPath[i])
                    lineTo(p.x, p.y)
                }
            }
            drawPath(
                path = path,
                color = Color(0xFF4FC3F7).copy(alpha = 0.65f),
                style = Stroke(width = 5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }

        // 4. Detected & manual walls
        project.walls.forEach { wall ->
            drawLine(
                color = if (wall.isManual) Color(0xFFFFB74D) else Color(0xFFE0E6ED),
                start = worldToScreen(wall.start),
                end = worldToScreen(wall.end),
                strokeWidth = 7f,
                cap = StrokeCap.Round
            )
        }

        pendingWallStart?.let { startPt ->
            drawCircle(color = Color(0xFFFFB74D), radius = 10f, center = worldToScreen(startPt))
        }

        // 5. Color-coded Wi-Fi RSSI sample dots
        project.samples.forEach { sample ->
            drawCircle(
                color = rssiToColor(sample.reading.rssiDbm),
                radius = 7f,
                center = worldToScreen(sample.position)
            )
        }

        // 6. Fixed Modem pin
        project.fixedModemLocation?.let { modemPt ->
            val px = worldToScreen(modemPt)
            drawCircle(color = Color(0xFFAB47BC), radius = 16f, center = px)
            drawCircle(color = Color.White, radius = 16f, center = px, style = Stroke(3f))
            drawContext.canvas.nativeCanvas.drawText("MODEM", px.x, px.y - 24f, labelPaint)
        }

        // 7. Live user position + heading cone
        val userPx = worldToScreen(userPose.position)
        val coneLength = 38f
        val halfAngle = (PI / 6.0).toFloat()
        val leftTip = Offset(
            userPx.x + coneLength * cos(userPose.yawRadians - halfAngle),
            userPx.y + coneLength * sin(userPose.yawRadians - halfAngle)
        )
        val rightTip = Offset(
            userPx.x + coneLength * cos(userPose.yawRadians + halfAngle),
            userPx.y + coneLength * sin(userPose.yawRadians + halfAngle)
        )
        val conePath = Path().apply {
            moveTo(userPx.x, userPx.y)
            lineTo(leftTip.x, leftTip.y)
            lineTo(rightTip.x, rightTip.y)
            close()
        }
        drawPath(conePath, color = Color(0xFF00E5FF).copy(alpha = 0.35f))
        drawCircle(color = Color(0xFF00E5FF), radius = 12f, center = userPx)
        drawCircle(color = Color.White, radius = 12f, center = userPx, style = Stroke(3f))

        // 8. Recommended Router / Extender / Mesh Pins & Backhaul Link
        if (recommendedNodes.size == 2) {
            val p1 = worldToScreen(recommendedNodes[0].position)
            val p2 = worldToScreen(recommendedNodes[1].position)
            val backhaul = recommendedNodes[1].backhaulRssiDbm
            val linkColor = if (backhaul == null) {
                Color(0xFF80CBC4)
            } else if (backhaul in -65f..-50f) {
                Color(0xFF00E676)
            } else {
                Color(0xFFFFD600)
            }

            drawLine(
                color = linkColor,
                start = p1,
                end = p2,
                strokeWidth = 5f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 12f), 0f)
            )

            val mid = Offset((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
            val linkText = backhaul?.let { "Link ${it.roundToInt()} dBm" } ?: "Wired Backhaul"
            drawContext.canvas.nativeCanvas.drawText(linkText, mid.x, mid.y - 12f, labelPaint)
        }

        recommendedNodes.forEach { node ->
            val px = worldToScreen(node.position)
            val pinColor = when (node.role) {
                NodeRole.PRIMARY_ROUTER, NodeRole.MESH_NODE_1 -> Color(0xFF00E676)
                NodeRole.EXTENDER, NodeRole.MESH_NODE_2 -> Color(0xFFFFCA28)
            }
            drawCircle(color = pinColor.copy(alpha = 0.25f), radius = 34f, center = px)
            drawCircle(color = pinColor, radius = 18f, center = px)
            drawCircle(color = Color.White, radius = 18f, center = px, style = Stroke(3.5f))
            drawContext.canvas.nativeCanvas.drawText(node.role.shortTag, px.x, px.y + 10f, labelPaint)
            drawContext.canvas.nativeCanvas.drawText(node.label, px.x, px.y - 26f, labelPaint)
        }
    }
}

fun rssiToColor(rssiDbm: Int): Color = when {
    rssiDbm >= -50 -> Color(0xFF00E676)
    rssiDbm >= -60 -> Color(0xFFAEEA00)
    rssiDbm >= -68 -> Color(0xFFFFD600)
    rssiDbm >= -75 -> Color(0xFFFF9100)
    else -> Color(0xFFFF1744)
}
