package com.wifimapper.app.domain.optimizer

import com.wifimapper.app.data.model.Point2D
import com.wifimapper.app.data.model.SurveyProject
import com.wifimapper.app.data.model.WallSegment
import com.wifimapper.app.domain.heatmap.HeatmapOverlay
import com.wifimapper.app.domain.heatmap.IdwHeatmapEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

enum class HardwareSetup(val label: String) {
    SINGLE_ROUTER("1 Router"),
    ROUTER_PLUS_EXTENDER("Router + Extender"),
    TWO_NODE_WIRED_AP("2 Nodes (Wired AP)"),
    TWO_NODE_WIRELESS_MESH("2 Nodes (Mesh)")
}

enum class NodeRole(val shortTag: String) {
    PRIMARY_ROUTER("R1"),
    EXTENDER("EXT"),
    MESH_NODE_1("M1"),
    MESH_NODE_2("M2")
}

data class RecommendedNode(
    val role: NodeRole,
    val label: String,
    val position: Point2D,
    val backhaulRssiDbm: Float? = null
)

data class OptimizationResult(
    val setup: HardwareSetup,
    val nodes: List<RecommendedNode>,
    val minPriorityRssiDbm: Float,
    val avgPriorityRssiDbm: Float,
    val modelParams: RfModelParams,
    val predictedHeatmap: HeatmapOverlay?
)

private data class EvalTarget(val point: Point2D, val weight: Float)

class RouterPlacementOptimizer(
    private val heatmapEngine: IdwHeatmapEngine = IdwHeatmapEngine()
) {
    companion object {
        private const val BACKHAUL_IDEAL_HIGH_DBM = -50.0f
        private const val BACKHAUL_IDEAL_LOW_DBM = -65.0f
        private const val CANDIDATE_STEP_METERS = 0.55f
        private const val INTERIOR_MARGIN_METERS = 1.15f
    }

    suspend fun optimize(
        project: SurveyProject,
        setup: HardwareSetup,
        lockPrimaryToModem: Boolean
    ): OptimizationResult? = withContext(Dispatchers.Default) {
        val candidates = buildInteriorCandidates(project)
        if (candidates.isEmpty()) return@withContext null

        val targets = buildPriorityTargets(project)
        if (targets.isEmpty()) return@withContext null

        val model = RfPropagationModel.calibrate(
            samples = project.samples,
            walls = project.walls,
            knownTxLocation = project.fixedModemLocation
        )

        val anchoredPrimary = if (lockPrimaryToModem) project.fixedModemLocation else null

        val nodes = when (setup) {
            HardwareSetup.SINGLE_ROUTER ->
                optimizeSingleRouter(candidates, targets, project.walls, model, anchoredPrimary)

            HardwareSetup.ROUTER_PLUS_EXTENDER ->
                optimizeRouterPlusExtender(candidates, targets, project.walls, model, anchoredPrimary)

            HardwareSetup.TWO_NODE_WIRED_AP ->
                optimizeTwoNodes(
                    candidates = candidates,
                    targets = targets,
                    walls = project.walls,
                    model = model,
                    anchoredFirst = anchoredPrimary,
                    wirelessBackhaul = false
                )

            HardwareSetup.TWO_NODE_WIRELESS_MESH ->
                optimizeTwoNodes(
                    candidates = candidates,
                    targets = targets,
                    walls = project.walls,
                    model = model,
                    anchoredFirst = anchoredPrimary,
                    wirelessBackhaul = true
                )
        }

        val (minRssi, avgRssi) = evaluateCoverageMetrics(nodes, targets, project.walls, model, setup)
        val predictedHeatmap = buildPredictedHeatmap(project, nodes, model, setup)

        OptimizationResult(
            setup = setup,
            nodes = nodes,
            minPriorityRssiDbm = minRssi,
            avgPriorityRssiDbm = avgRssi,
            modelParams = model.params,
            predictedHeatmap = predictedHeatmap
        )
    }

    private fun optimizeSingleRouter(
        candidates: List<Point2D>,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        anchoredPrimary: Point2D?
    ): List<RecommendedNode> {
        if (anchoredPrimary != null) {
            return listOf(RecommendedNode(NodeRole.PRIMARY_ROUTER, "Primary Router", anchoredPrimary))
        }

        var bestPos = candidates.first()
        var bestScore = Float.NEGATIVE_INFINITY

        for (cand in candidates) {
            val score = scoreSingle(cand, targets, walls, model)
            if (score > bestScore) {
                bestScore = score
                bestPos = cand
            }
        }
        return listOf(RecommendedNode(NodeRole.PRIMARY_ROUTER, "Primary Router", bestPos))
    }

    private fun optimizeRouterPlusExtender(
        candidates: List<Point2D>,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        anchoredPrimary: Point2D?
    ): List<RecommendedNode> {
        val primary = optimizeSingleRouter(candidates, targets, walls, model, anchoredPrimary).first()

        var bestExt = candidates.first()
        var bestBackhaul = model.predictRssi(primary.position, bestExt, walls)
        var bestScore = Float.NEGATIVE_INFINITY

        for (cand in candidates) {
            val backhaul = model.predictRssi(primary.position, cand, walls)
            val backhaulPenalty = wirelessBackhaulPenalty(backhaul)
            val coverageScore = scorePair(
                p1 = primary.position,
                p2 = cand,
                targets = targets,
                walls = walls,
                model = model,
                secondaryBackhaulDbm = backhaul
            )
            val totalScore = coverageScore - backhaulPenalty
            if (totalScore > bestScore) {
                bestScore = totalScore
                bestExt = cand
                bestBackhaul = backhaul
            }
        }

        return listOf(
            primary,
            RecommendedNode(
                role = NodeRole.EXTENDER,
                label = "Extender (${bestBackhaul.roundToInt()} dBm link)",
                position = bestExt,
                backhaulRssiDbm = bestBackhaul
            )
        )
    }

    private fun optimizeTwoNodes(
        candidates: List<Point2D>,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        anchoredFirst: Point2D?,
        wirelessBackhaul: Boolean
    ): List<RecommendedNode> {
        if (anchoredFirst != null) {
            var bestSecond = candidates.first()
            var bestScore = Float.NEGATIVE_INFINITY
            var bestLink: Float? = null

            for (cand in candidates) {
                val link = if (wirelessBackhaul) model.predictRssi(anchoredFirst, cand, walls) else null
                val penalty = if (link != null) wirelessBackhaulPenalty(link) else 0f
                val score = scorePair(anchoredFirst, cand, targets, walls, model, link) - penalty
                if (score > bestScore) {
                    bestScore = score
                    bestSecond = cand
                    bestLink = link
                }
            }
            return listOf(
                RecommendedNode(NodeRole.MESH_NODE_1, "Primary Node", anchoredFirst),
                RecommendedNode(
                    role = NodeRole.MESH_NODE_2,
                    label = if (wirelessBackhaul) "Mesh Node (${bestLink?.roundToInt()} dBm)" else "Wired AP 2",
                    position = bestSecond,
                    backhaulRssiDbm = bestLink
                )
            )
        }

        val (bestA, bestB) = if (candidates.size <= 85) {
            exactTwoCenterSearch(candidates, targets, walls, model, wirelessBackhaul)
        } else {
            simulatedAnnealingTwoCenter(candidates, targets, walls, model, wirelessBackhaul)
        }

        val linkDbm = if (wirelessBackhaul) model.predictRssi(bestA, bestB, walls) else null
        return listOf(
            RecommendedNode(NodeRole.MESH_NODE_1, if (wirelessBackhaul) "Mesh Primary" else "Wired AP 1", bestA),
            RecommendedNode(
                role = NodeRole.MESH_NODE_2,
                label = if (wirelessBackhaul) "Mesh Node (${linkDbm?.roundToInt()} dBm)" else "Wired AP 2",
                position = bestB,
                backhaulRssiDbm = linkDbm
            )
        )
    }

    private fun exactTwoCenterSearch(
        candidates: List<Point2D>,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        wirelessBackhaul: Boolean
    ): Pair<Point2D, Point2D> {
        var bestA = candidates.first()
        var bestB = candidates.last()
        var bestScore = Float.NEGATIVE_INFINITY

        for (i in candidates.indices) {
            for (j in i + 1 until candidates.size) {
                val p1 = candidates[i]
                val p2 = candidates[j]
                val link = if (wirelessBackhaul) model.predictRssi(p1, p2, walls) else null
                val penalty = if (link != null) wirelessBackhaulPenalty(link) else 0f
                val score = scorePair(p1, p2, targets, walls, model, link) - penalty
                if (score > bestScore) {
                    bestScore = score
                    bestA = p1
                    bestB = p2
                }
            }
        }
        return bestA to bestB
    }

    private fun simulatedAnnealingTwoCenter(
        candidates: List<Point2D>,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        wirelessBackhaul: Boolean
    ): Pair<Point2D, Point2D> {
        val rng = Random(42)
        val n = candidates.size
        var idx1 = 0
        var idx2 = n / 2

        fun eval(i1: Int, i2: Int): Float {
            val p1 = candidates[i1]
            val p2 = candidates[i2]
            val link = if (wirelessBackhaul) model.predictRssi(p1, p2, walls) else null
            val penalty = if (link != null) wirelessBackhaulPenalty(link) else 0f
            return scorePair(p1, p2, targets, walls, model, link) - penalty
        }

        var currentScore = eval(idx1, idx2)
        var bestIdx1 = idx1
        var bestIdx2 = idx2
        var bestScore = currentScore

        var temp = 12.0
        val cooling = 0.992
        val iterations = 900

        repeat(iterations) {
            val cand1 = if (rng.nextBoolean()) rng.nextInt(n) else idx1
            val cand2 = if (rng.nextBoolean()) rng.nextInt(n) else idx2
            if (cand1 == cand2) return@repeat

            val nextScore = eval(cand1, cand2)
            val delta = nextScore - currentScore
            if (delta > 0f || rng.nextDouble() < exp(delta / temp)) {
                idx1 = cand1
                idx2 = cand2
                currentScore = nextScore
                if (currentScore > bestScore) {
                    bestScore = currentScore
                    bestIdx1 = idx1
                    bestIdx2 = idx2
                }
            }
            temp = max(temp * cooling, 0.05)
        }
        return candidates[bestIdx1] to candidates[bestIdx2]
    }

    private fun scoreSingle(
        tx: Point2D,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel
    ): Float {
        var worst = Float.POSITIVE_INFINITY
        var weightedSum = 0f
        var weightTotal = 0f

        for (t in targets) {
            val rssi = model.predictRssi(tx, t.point, walls)
            if (rssi < worst) worst = rssi
            weightedSum += rssi * t.weight
            weightTotal += t.weight
        }
        val avg = if (weightTotal > 0f) weightedSum / weightTotal else -100f
        return 0.65f * worst + 0.35f * avg
    }

    private fun scorePair(
        p1: Point2D,
        p2: Point2D,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        secondaryBackhaulDbm: Float?
    ): Float {
        val backhaulDegradation = if (secondaryBackhaulDbm != null && secondaryBackhaulDbm < BACKHAUL_IDEAL_LOW_DBM) {
            (BACKHAUL_IDEAL_LOW_DBM - secondaryBackhaulDbm) * 1.2f
        } else {
            0f
        }

        var worst = Float.POSITIVE_INFINITY
        var weightedSum = 0f
        var weightTotal = 0f

        for (t in targets) {
            val r1 = model.predictRssi(p1, t.point, walls)
            val r2 = model.predictRssi(p2, t.point, walls) - backhaulDegradation
            val effective = max(r1, r2)
            if (effective < worst) worst = effective
            weightedSum += effective * t.weight
            weightTotal += t.weight
        }
        val avg = if (weightTotal > 0f) weightedSum / weightTotal else -100f
        return 0.65f * worst + 0.35f * avg
    }

    private fun wirelessBackhaulPenalty(backhaulDbm: Float): Float = when {
        backhaulDbm < BACKHAUL_IDEAL_LOW_DBM -> {
            val deficit = BACKHAUL_IDEAL_LOW_DBM - backhaulDbm
            deficit * 1.8f + deficit * deficit * 0.12f
        }
        backhaulDbm > BACKHAUL_IDEAL_HIGH_DBM -> {
            val excess = backhaulDbm - BACKHAUL_IDEAL_HIGH_DBM
            excess * 0.65f
        }
        else -> 0f
    }

    private fun evaluateCoverageMetrics(
        nodes: List<RecommendedNode>,
        targets: List<EvalTarget>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        setup: HardwareSetup
    ): Pair<Float, Float> {
        var minRssi = Float.POSITIVE_INFINITY
        var sum = 0f
        for (t in targets) {
            val rssi = predictSystemRssiAt(t.point, nodes, walls, model, setup)
            if (rssi < minRssi) minRssi = rssi
            sum += rssi
        }
        return minRssi to (sum / targets.size.coerceAtLeast(1))
    }

    private fun predictSystemRssiAt(
        point: Point2D,
        nodes: List<RecommendedNode>,
        walls: List<WallSegment>,
        model: RfPropagationModel,
        setup: HardwareSetup
    ): Float {
        var best = -100f
        for (node in nodes) {
            val raw = model.predictRssi(node.position, point, walls)
            val degradation = if (
                (setup == HardwareSetup.ROUTER_PLUS_EXTENDER || setup == HardwareSetup.TWO_NODE_WIRELESS_MESH) &&
                node.backhaulRssiDbm != null &&
                node.backhaulRssiDbm < BACKHAUL_IDEAL_LOW_DBM
            ) {
                (BACKHAUL_IDEAL_LOW_DBM - node.backhaulRssiDbm) * 1.2f
            } else {
                0f
            }
            best = max(best, raw - degradation)
        }
        return best
    }

    private fun buildInteriorCandidates(project: SurveyProject): List<Point2D> {
        val anchorPts = buildList {
            addAll(project.walkedPath)
            project.samples.forEach { add(it.position) }
            project.zones.forEach { add(it.center) }
        }
        if (anchorPts.isEmpty()) return emptyList()

        val minX = anchorPts.minOf { it.x }
        val maxX = anchorPts.maxOf { it.x }
        val minY = anchorPts.minOf { it.y }
        val maxY = anchorPts.maxOf { it.y }

        val span = max(maxX - minX, maxY - minY).coerceAtLeast(1f)
        val step = max(CANDIDATE_STEP_METERS, span / 18f)

        val candidates = mutableListOf<Point2D>()
        var y = minY
        while (y <= maxY + 0.01f) {
            var x = minX
            while (x <= maxX + 0.01f) {
                val pt = Point2D(x, y)
                val nearWalk = project.walkedPath.any { it.distanceTo(pt) <= INTERIOR_MARGIN_METERS } ||
                    project.samples.any { it.position.distanceTo(pt) <= INTERIOR_MARGIN_METERS } ||
                    project.zones.any { it.center.distanceTo(pt) <= it.radiusMeters }
                if (nearWalk) candidates.add(pt)
                x += step
            }
            y += step
        }
        return candidates
    }

    private fun buildPriorityTargets(project: SurveyProject): List<EvalTarget> {
        if (project.zones.isNotEmpty()) {
            return buildList {
                for (zone in project.zones) {
                    val r = zone.radiusMeters * 0.5f
                    val w = zone.priority.weight
                    add(EvalTarget(zone.center, w * 1.5f))
                    add(EvalTarget(Point2D(zone.center.x + r, zone.center.y), w))
                    add(EvalTarget(Point2D(zone.center.x - r, zone.center.y), w))
                    add(EvalTarget(Point2D(zone.center.x, zone.center.y + r), w))
                    add(EvalTarget(Point2D(zone.center.x, zone.center.y - r), w))
                }
            }
        }
        val source = project.walkedPath.ifEmpty { project.samples.map { it.position } }
        val stride = max(1, source.size / 30)
        return source.filterIndexed { idx, _ -> idx % stride == 0 }.map { EvalTarget(it, 1.0f) }
    }

    private fun buildPredictedHeatmap(
        project: SurveyProject,
        nodes: List<RecommendedNode>,
        model: RfPropagationModel,
        setup: HardwareSetup
    ): HeatmapOverlay? {
        val anchorPts = buildList {
            addAll(project.walkedPath)
            project.samples.forEach { add(it.position) }
            project.zones.forEach { add(it.center) }
        }
        if (anchorPts.isEmpty() || nodes.isEmpty()) return null

        val padding = 1.8f
        val minX = anchorPts.minOf { it.x } - padding
        val maxX = anchorPts.maxOf { it.x } + padding
        val minY = anchorPts.minOf { it.y } - padding
        val maxY = anchorPts.maxOf { it.y } + padding

        val worldW = (maxX - minX).coerceAtLeast(1f)
        val worldH = (maxY - minY).coerceAtLeast(1f)
        val maxDim = 180
        val cellSize = max(0.22f, max(worldW, worldH) / maxDim.toFloat())
        val gridW = ceil(worldW / cellSize).toInt().coerceIn(2, maxDim)
        val gridH = ceil(worldH / cellSize).toInt().coerceIn(2, maxDim)

        val rssiGrid = FloatArray(gridW * gridH)
        val alphaGrid = FloatArray(gridW * gridH)

        val ax = FloatArray(anchorPts.size) { anchorPts[it].x }
        val ay = FloatArray(anchorPts.size) { anchorPts[it].y }
        val fadeStart = 2.0f
        val maxInfluence = 3.6f

        for (row in 0 until gridH) {
            val wy = minY + (row + 0.5f) * cellSize
            val rowOffset = row * gridW
            for (col in 0 until gridW) {
                val wx = minX + (col + 0.5f) * cellSize
                var minDist = Float.MAX_VALUE
                for (i in ax.indices) {
                    val d = hypot(wx - ax[i], wy - ay[i])
                    if (d < minDist) minDist = d
                }

                val idx = rowOffset + col
                if (minDist >= maxInfluence) {
                    rssiGrid[idx] = -100f
                    alphaGrid[idx] = 0f
                } else {
                    rssiGrid[idx] = predictSystemRssiAt(Point2D(wx, wy), nodes, project.walls, model, setup)
                    alphaGrid[idx] = if (minDist <= fadeStart) {
                        1f
                    } else {
                        val t = (minDist - fadeStart) / (maxInfluence - fadeStart)
                        1f - (t * t * (3f - 2f * t))
                    }
                }
            }
        }

        return heatmapEngine.renderRssiGrid(
            rssiGrid = rssiGrid,
            alphaGrid = alphaGrid,
            gridW = gridW,
            gridH = gridH,
            minWorld = Point2D(minX, minY),
            maxWorld = Point2D(minX + gridW * cellSize, minY + gridH * cellSize),
            isPredicted = true
        )
    }
}
