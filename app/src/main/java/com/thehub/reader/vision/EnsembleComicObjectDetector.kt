package com.thehub.reader.vision

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.ReadingDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min

/**
 * Estrategia de fusión multi-modelo con consenso jerárquico por roles (`PROPOSER` vs `CORROBORATOR`):
 *  - Los agentes `PROPOSER` lideran según el perfil visual detectado (`ComicVisualProfile`) y la dirección.
 *  - Los agentes `CORROBORATOR` NO pueden crear cajas sueltas por su cuenta: solo refuerzan y refinan
 *    cajas propuestas por un agente principal, eliminando las colisiones entre modelos.
 */
class EnsembleComicObjectDetector(
    private val entries: List<ModelEntry>,
    private val fusionIouThreshold: Float = 0.48f,
    private val secondaryIouThreshold: Float = 0.45f,
    private val containmentThreshold: Float = 0.82f,
    private val consensusBonusPerPeer: Float = 0.09f,
    private val singleModelScale: Float = 0.94f
) : ComicObjectDetector, Closeable {

    enum class AgentRole {
        PROPOSER,
        CORROBORATOR,
        DISABLED
    }

    data class ModelEntry(
        val id: String,
        val detector: ComicObjectDetector,
        val allowedLabels: Set<String> = setOf("panel", "bubble"),
        val ltrWeight: Float = 1.0f,
        val rtlWeight: Float = 1.0f
    ) {
        fun weightFor(direction: ReadingDirection): Float =
            if (direction == ReadingDirection.RTL) rtlWeight else ltrWeight
    }

    @Volatile
    var activeDirection: ReadingDirection = ReadingDirection.LTR

    @Volatile
    var activeVisualProfile: ComicVisualProfile = ComicVisualProfile.DEFAULT

    private data class RoleAssignment(
        val role: AgentRole,
        val weight: Float
    )

    private data class WeightedDetection(
        val modelIndex: Int,
        val role: AgentRole,
        val label: String,
        val rawConfidence: Float,
        val modelWeight: Float,
        val box: Rect
    ) {
        val weightedScore: Float get() = rawConfidence * modelWeight
    }

    private class FusionCluster(first: WeightedDetection) {
        val label: String = first.label
        private val modelIndices = mutableSetOf(first.modelIndex)
        var hasProposer: Boolean = (first.role == AgentRole.PROPOSER)
            private set

        private var sumWeight = first.weightedScore.coerceAtLeast(1e-4f)
        private var sumLeft = first.box.left * sumWeight
        private var sumTop = first.box.top * sumWeight
        private var sumRight = first.box.right * sumWeight
        private var sumBottom = first.box.bottom * sumWeight
        private var maxProposerConfidence = if (first.role == AgentRole.PROPOSER) first.rawConfidence else 0f
        private var maxRawConfidence = first.rawConfidence
        val bestRawConfidence: Float get() = maxRawConfidence

        var fusedBox: Rect = first.box
            private set

        fun add(det: WeightedDetection) {
            modelIndices.add(det.modelIndex)
            if (det.role == AgentRole.PROPOSER) {
                hasProposer = true
                if (det.rawConfidence > maxProposerConfidence) {
                    maxProposerConfidence = det.rawConfidence
                }
            }
            val w = det.weightedScore.coerceAtLeast(1e-4f)
            sumWeight += w
            sumLeft += det.box.left * w
            sumTop += det.box.top * w
            sumRight += det.box.right * w
            sumBottom += det.box.bottom * w
            if (det.rawConfidence > maxRawConfidence) {
                maxRawConfidence = det.rawConfidence
            }
            fusedBox = Rect(
                left = (sumLeft / sumWeight).coerceIn(0f, 1f),
                top = (sumTop / sumWeight).coerceIn(0f, 1f),
                right = (sumRight / sumWeight).coerceIn(0f, 1f),
                bottom = (sumBottom / sumWeight).coerceIn(0f, 1f)
            )
        }

        fun toRawDetection(
            totalProposersForLabel: Int,
            consensusBonusPerPeer: Float,
            singleModelScale: Float
        ): RawObjectDetection {
            val distinctPeers = (modelIndices.size - 1).coerceAtLeast(0)
            val baseConfidence = if (maxProposerConfidence > 0f) maxProposerConfidence else maxRawConfidence
            val adjusted = if (distinctPeers > 0) {
                (baseConfidence * (1f + consensusBonusPerPeer * distinctPeers)).coerceIn(0f, 1f)
            } else if (totalProposersForLabel > 1) {
                (baseConfidence * singleModelScale).coerceIn(0f, 1f)
            } else {
                baseConfidence.coerceIn(0f, 1f)
            }
            return RawObjectDetection(
                label = label,
                confidence = adjusted,
                normalizedBox = fusedBox
            )
        }
    }

    override suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection> {
        if (entries.isEmpty()) return emptyList()
        val direction = activeDirection
        val profile = activeVisualProfile

        val assignments = entries.map { resolveRoleAssignment(it, direction, profile) }

        val perModelDetections: List<List<WeightedDetection>> = coroutineScope {
            entries.mapIndexed { idx, entry ->
                async {
                    val assignment = assignments[idx]
                    if (assignment.role == AgentRole.DISABLED || assignment.weight <= 0f) {
                        return@async emptyList()
                    }
                    try {
                        entry.detector.detectObjects(bitmap)
                            .filter { det ->
                                det.normalizedBox.width > 0.002f &&
                                    det.normalizedBox.height > 0.002f &&
                                    entry.allowedLabels.any { it.equals(det.label, ignoreCase = true) }
                            }
                            .map { det ->
                                WeightedDetection(
                                    modelIndex = idx,
                                    role = assignment.role,
                                    label = det.label.lowercase(),
                                    rawConfidence = det.confidence,
                                    modelWeight = assignment.weight,
                                    box = det.normalizedBox
                                )
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "Detector ${entry.id} falló en página; continuando con el resto", e)
                        emptyList()
                    }
                }
            }.awaitAll()
        }

        val allDetections = perModelDetections.flatten()
        if (allDetections.isEmpty()) return emptyList()

        val fusedByClass = allDetections
            .groupBy { it.label }
            .flatMap { (label, detections) ->
                val proposersForLabel = entries.indices.count { idx ->
                    assignments[idx].role == AgentRole.PROPOSER &&
                        assignments[idx].weight > 0f &&
                        entries[idx].allowedLabels.any { it.equals(label, ignoreCase = true) }
                }
                fuseClassDetections(detections, proposersForLabel)
            }

        return suppressResidualDuplicates(fusedByClass)
    }

    private fun resolveRoleAssignment(
        entry: ModelEntry,
        direction: ReadingDirection,
        profile: ComicVisualProfile
    ): RoleAssignment {
        val base = entry.weightFor(direction)
        if (base <= 0f) return RoleAssignment(AgentRole.DISABLED, 0f)

        val isBw = profile.colorMode == ComicColorMode.BW_INK
        val isRtl = direction == ReadingDirection.RTL

        return when (entry.id) {
            "manga_panel_yolo26n" -> when {
                isBw -> RoleAssignment(AgentRole.PROPOSER, max(base, 1.35f))
                isRtl -> RoleAssignment(AgentRole.PROPOSER, base)
                else -> RoleAssignment(AgentRole.CORROBORATOR, 0.70f)
            }
            "panel_v1" -> when {
                isBw && isRtl -> RoleAssignment(AgentRole.CORROBORATOR, 0.75f)
                isBw -> RoleAssignment(AgentRole.CORROBORATOR, 0.85f)
                else -> RoleAssignment(AgentRole.PROPOSER, max(base, 1.25f))
            }
            "yolo_seeneva" -> RoleAssignment(
                AgentRole.PROPOSER,
                if (isBw || isRtl) max(base, 1.25f) else base
            )
            "bubble_v1" -> RoleAssignment(
                AgentRole.PROPOSER,
                if (!isBw) max(base, 1.15f) else base
            )
            else -> RoleAssignment(AgentRole.PROPOSER, base)
        }
    }

    private fun fuseClassDetections(
        detections: List<WeightedDetection>,
        proposersForLabel: Int
    ): List<RawObjectDetection> {
        val sorted = detections.sortedWith(
            compareBy<WeightedDetection> { it.role != AgentRole.PROPOSER }
                .thenByDescending { it.weightedScore }
        )
        val clusters = ArrayList<FusionCluster>()

        for (det in sorted) {
            var bestCluster: FusionCluster? = null
            var bestIou = fusionIouThreshold
            for (cluster in clusters) {
                val overlap = iou(cluster.fusedBox, det.box)
                if (overlap >= bestIou) {
                    bestIou = overlap
                    bestCluster = cluster
                }
            }
            if (bestCluster != null) {
                bestCluster.add(det)
            } else if (det.role == AgentRole.PROPOSER || proposersForLabel == 0 ||
                det.rawConfidence >= SOLO_CORROBORATOR_MIN_CONFIDENCE
            ) {
                clusters.add(FusionCluster(det))
            }
        }

        return clusters
            // Un corroborador solo no crea cajas sueltas... salvo que esté muy seguro: si el proponente
            // falló, descartarlas hacía que se saltaran viñetas y globos enteros.
            .filter { it.hasProposer || proposersForLabel == 0 || it.bestRawConfidence >= SOLO_CORROBORATOR_MIN_CONFIDENCE }
            .map { cluster ->
                cluster.toRawDetection(
                    totalProposersForLabel = proposersForLabel,
                    consensusBonusPerPeer = consensusBonusPerPeer,
                    singleModelScale = singleModelScale
                )
            }
    }

    private fun suppressResidualDuplicates(
        detections: List<RawObjectDetection>
    ): List<RawObjectDetection> {
        val kept = ArrayList<RawObjectDetection>()
        for (cand in detections.sortedByDescending { it.confidence }) {
            val duplicated = kept.any { existing ->
                existing.label == cand.label && (
                    iou(existing.normalizedBox, cand.normalizedBox) >= secondaryIouThreshold ||
                        isNearDuplicateContainment(existing.normalizedBox, cand.normalizedBox)
                    )
            }
            if (!duplicated) kept.add(cand)
        }
        return kept
    }

    private fun isNearDuplicateContainment(a: Rect, b: Rect): Boolean {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val areaA = a.width * a.height
        val areaB = b.width * b.height
        val small = min(areaA, areaB)
        val large = max(areaA, areaB)
        if (small <= 0f || large <= 0f) return false
        return (inter / small) >= containmentThreshold && (small / large) >= 0.40f
    }

    private fun iou(a: Rect, b: Rect): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 1e-6f) 0f else inter / union
    }

    override fun close() {
        entries.map { it.detector }
            .distinct()
            .forEach { (it as? Closeable)?.close() }
    }

    private companion object {
        const val TAG = "EnsembleDetector"
        private const val SOLO_CORROBORATOR_MIN_CONFIDENCE = 0.55f
    }
}
