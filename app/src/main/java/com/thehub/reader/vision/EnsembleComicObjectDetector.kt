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
 * Estrategia de fusión multi-modelo (Ensemble + Weighted Boxes Fusion + Supresión de Duplicados)
 * diseñada para combinar varios detectores TFLite:
 *  - `panel_detector.tflite` + `manga-panel-detector-yolo26n.tflite` para viñetas
 *  - `bubble_detector.tflite` + `yolo_seeneva.tflite` para globos de texto
 * sin duplicar jamás pasos de cámara (`CameraStep`).
 */
class EnsembleComicObjectDetector(
    private val entries: List<ModelEntry>,
    private val fusionIouThreshold: Float = 0.50f,
    private val secondaryIouThreshold: Float = 0.45f,
    private val containmentThreshold: Float = 0.82f,
    private val consensusBonusPerPeer: Float = 0.08f,
    private val singleModelScale: Float = 0.94f
) : ComicObjectDetector, Closeable {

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

    private data class WeightedDetection(
        val modelIndex: Int,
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

        private var sumWeight = first.weightedScore.coerceAtLeast(1e-4f)
        private var sumLeft = first.box.left * sumWeight
        private var sumTop = first.box.top * sumWeight
        private var sumRight = first.box.right * sumWeight
        private var sumBottom = first.box.bottom * sumWeight
        private var maxRawConfidence = first.rawConfidence

        var fusedBox: Rect = first.box
            private set

        fun add(det: WeightedDetection) {
            modelIndices.add(det.modelIndex)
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
            totalModelsForLabel: Int,
            consensusBonusPerPeer: Float,
            singleModelScale: Float
        ): RawObjectDetection {
            val distinctPeers = (modelIndices.size - 1).coerceAtLeast(0)
            val baseConfidence = maxRawConfidence
            val adjusted = if (distinctPeers > 0) {
                (baseConfidence * (1f + consensusBonusPerPeer * distinctPeers)).coerceIn(0f, 1f)
            } else if (totalModelsForLabel > 1) {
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

        val perModelDetections: List<List<WeightedDetection>> = coroutineScope {
            entries.mapIndexed { idx, entry ->
                async {
                    val weight = effectiveWeightFor(entry, direction, profile)
                    if (weight <= 0f) return@async emptyList()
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
                                    label = det.label.lowercase(),
                                    rawConfidence = det.confidence,
                                    modelWeight = weight,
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
                val modelsContributingToLabel = entries.count { entry ->
                    entry.weightFor(direction) > 0f &&
                        entry.allowedLabels.any { it.equals(label, ignoreCase = true) }
                }
                fuseClassDetections(detections, modelsContributingToLabel)
            }

        return suppressResidualDuplicates(fusedByClass)
    }

    private fun fuseClassDetections(
        detections: List<WeightedDetection>,
        modelsContributingToLabel: Int
    ): List<RawObjectDetection> {
        val sorted = detections.sortedByDescending { it.weightedScore }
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
            } else {
                clusters.add(FusionCluster(det))
            }
        }

        return clusters.map { cluster ->
            cluster.toRawDetection(
                totalModelsForLabel = modelsContributingToLabel,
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

    private fun effectiveWeightFor(
        entry: ModelEntry,
        direction: ReadingDirection,
        profile: ComicVisualProfile
    ): Float {
        val base = entry.weightFor(direction)
        if (base <= 0f) return 0f
        return when (entry.id) {
            "manga_panel_yolo26n" -> when {
                profile.colorMode == ComicColorMode.FULL_COLOR && direction == ReadingDirection.LTR -> 0f
                profile.colorMode == ComicColorMode.BW_INK -> max(base, 1.28f)
                else -> base
            }
            "panel_v1" -> when {
                profile.colorMode == ComicColorMode.BW_INK && direction == ReadingDirection.RTL -> base * 0.85f
                else -> base
            }
            else -> base
        }
    }

    private fun iou(a: Rect, b: Rect): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 0f) 0f else inter / union
    }

    override fun close() {
        entries.map { it.detector }
            .distinct()
            .forEach { (it as? Closeable)?.close() }
    }

    private companion object {
        const val TAG = "EnsembleDetector"
    }
}
