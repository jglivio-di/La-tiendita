package com.thehub.reader.vision

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.ReadingDirection
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min

/**
 * Estrategia de fusión multi-modelo (Ensemble + Weighted Boxes Fusion + Supresión de Duplicados)
 * diseñada para combinar varios detectores TFLite (por ejemplo:
 *  - `panel_detector.tflite` + `manga-panel-detector-yolo26n.tflite` para viñetas
 *  - `bubble_detector.tflite` + `yolo_seeneva.tflite` para globos de texto)
 * sin duplicar jamás pasos de cámara (`CameraStep`).
 *
 * Cómo evita pasos duplicados:
 *  1. Ejecuta los detectores en paralelo y etiqueta cada detección con el peso del modelo y la
 *     dirección de lectura activa (`LTR` cómic occidental vs `RTL` manga).
 *  2. **Weighted Boxes Fusion (WBF):** Agrupa detecciones de la misma clase cuyo `IoU >= fusionIouThreshold`
 *     y calcula un único rectángulo promediado por `confianza * pesoModelo`, recompensando el
 *     consenso entre modelos distintos (`consensusBonus`) y manteniendo detecciones sólidas de
 *     un solo modelo cuando el otro no las vio.
 *  3. **Pasada secundaria NMS + Contención:** Elimina cajas residuales con `IoU >= secondaryIouThreshold`
 *     o cajas anidadas redundantes (`containment >= containmentThreshold` con área comparable),
 *     garantizando que una misma viñeta o globo nunca produzca dos encuadres consecutivos.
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
        private val members = mutableListOf(first)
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
            members.add(det)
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
                // Si hay 2+ modelos para esa clase y solo 1 detectó la caja, aplicamos un factor
                // suave para filtrar ruido débil sin perder detecciones genuinas de alta confianza.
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

        val perModelDetections: List<List<WeightedDetection>> = coroutineScope {
            entries.mapIndexed { idx, entry ->
                async {
                    val weight = entry.weightFor(direction)
                    if (weight <= 0f) return@async emptyList()
                    entry.detector.detectObjects(bitmap)
                        .filter { det ->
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

    /**
     * Segunda pasada de limpieza: evita que dos cajas fusionadas que aún se solapan mucho
     * (por ejemplo, una caja un poco más amplia del modelo de manga y otra más ajustada del
     * modelo occidental) generen pasos de cámara duplicados.
     */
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
        return if (union <= 0f) 0f else inter / union
    }

    override fun close() {
        entries.map { it.detector }
            .distinct()
            .forEach { (it as? Closeable)?.close() }
    }
}
