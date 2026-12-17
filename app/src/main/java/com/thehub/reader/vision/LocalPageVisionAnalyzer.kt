package com.thehub.reader.vision

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.util.Log
import android.graphics.RectF
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.DetectedPanel
import com.thehub.reader.model.RawPoint
import com.thehub.reader.viewmodel.PageVisionAnalyzer
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class RawObjectDetection(
    val label: String,
    val confidence: Float,
    val normalizedBox: Rect
)

interface ComicObjectDetector {
    suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection>
}

interface BubbleOcrEngine {
    suspend fun recognizeText(croppedBubble: Bitmap): String?
}

private const val OCR_PAD = 0.04f
private const val MIN_BUBBLE_AREA_RATIO = 0.0040f
private const val MIN_BUBBLE_SIDE_RATIO = 0.026f
private const val MIN_FALLBACK_OCR_CONFIDENCE = 0.74f
private const val MAX_FALLBACK_AREA_RATIO = 0.30f

class LocalPageVisionAnalyzer(
    private val detector: ComicObjectDetector,
    private val ocrEngine: BubbleOcrEngine? = null,
    private val minPanelConfidence: Float = 0.44f,
    private val minBubbleConfidence: Float = 0.52f,
    /** Con OCR activo, un globo sin texto (con contorno real cerrado) se acepta con alta confianza. */
    private val minConfidenceWithoutText: Float = 0.72f,
    /** Dirección de lectura vigente (el refinador la usa para expandir viñetas con globos huérfanos). */
    private val isRtlProvider: () -> Boolean = { false },
    private val visualProfileProvider: () -> ComicVisualProfile = { ComicVisualProfile.DEFAULT }
) : PageVisionAnalyzer, Closeable {

    private data class BubbleCandidate(
        val bubble: DetectedBubble,
        val usedFallback: Boolean
    )

    override fun close() {
        (detector as? Closeable)?.close()
        (ocrEngine as? Closeable)?.close()
    }

    override suspend fun analyzePage(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>> {
        val androidBitmap = bitmap.asAndroidBitmap()
        val detected = detector.detectObjects(androidBitmap)
        // Posproceso espacial (cartelas, viñetas partidas, globos huérfanos) + rescate de viñetas mudas
        val rawDetections = refineDetections(androidBitmap, detected)

        val panelItems = rawDetections
            .filter { it.label.equals("panel", ignoreCase = true) && it.confidence >= minPanelConfidence }
        val panelConfidences = panelItems.map { it.confidence }
        val rawPanels = panelItems.mapIndexed { idx, det ->
            val clamped = det.normalizedBox.clampUnit()
            DetectedPanel(
                id = idx + 1,
                bounds = clamped,
                polygon = clamped.toQuadPolygon()
            )
        }

        // Orden correcto: detectar -> filtrar mini-detecciones -> contorno -> separar globos pegados -> OCR -> depurar falsos positivos.
        val detectedCandidates = rawDetections
            .filter { det ->
                if (!det.label.equals("bubble", ignoreCase = true) || det.confidence < minBubbleConfidence) {
                    return@filter false
                }
                val box = det.normalizedBox.clampUnit()
                isValidBubbleSize(box)
            }
            .mapIndexed { idx, det ->
                val clamped = det.normalizedBox.clampUnit()
                val contour = BubbleContourExtractor.extractOrganicContourWithMeta(
                    bitmap = androidBitmap,
                    normalizedBox = clamped,
                    visualProfile = visualProfileProvider()
                )
                val effectiveBounds = if (!contour.usedFallback && contour.polygon.size >= 4) {
                    polygonBounds(contour.polygon, clamped)
                } else {
                    clamped
                }
                BubbleCandidate(
                    bubble = DetectedBubble(
                        id = idx + 1,
                        bounds = effectiveBounds,
                        polygon = contour.polygon,
                        ocrText = null,
                        confidence = det.confidence
                    ),
                    usedFallback = contour.usedFallback
                )
            }

        val splitCandidates = detectedCandidates
            .flatMap { cand ->
                BubbleSplitter.splitIfMerged(cand.bubble)
                    .filter { isValidBubbleSize(it.bounds) }
                    .map { split -> BubbleCandidate(split, cand.usedFallback) }
            }
            .mapIndexed { idx, cand -> cand.copy(bubble = cand.bubble.copy(id = idx + 1)) }

        val ocrFiltered = if (ocrEngine == null) {
            splitCandidates
        } else {
            // Máximo 2 OCR a la vez: antes se lanzaban todos juntos (un recorte + un reconocimiento por globo).
            val ocrPermits = Semaphore(2)
            coroutineScope {
                splitCandidates
                    .map { cand ->
                        async {
                            val text = ocrPermits.withPermit { extractBubbleText(androidBitmap, cand.bubble.bounds) }
                            cand.copy(bubble = cand.bubble.copy(ocrText = text))
                        }
                    }
                    .awaitAll()
                    .filter { cand ->
                        val b = cand.bubble
                        val area = b.bounds.width * b.bounds.height
                        if (cand.usedFallback) {
                            // Un contorno fallido (sin interior claro encerrado) suele ser rostro o fondo:
                            // solo se conserva si tiene texto claro, alta confianza y tamaño razonable.
                            b.ocrText != null &&
                                b.confidence >= MIN_FALLBACK_OCR_CONFIDENCE &&
                                area <= MAX_FALLBACK_AREA_RATIO
                        } else {
                            b.ocrText != null ||
                                (b.confidence >= minConfidenceWithoutText &&
                                    area >= MIN_BUBBLE_AREA_RATIO * 2.5f)
                        }
                    }
            }
        }

        val bubbles = deduplicateOverlappingBubbles(ocrFiltered)
            .mapIndexed { idx, cand -> cand.bubble.copy(id = idx + 1) }

        val profile = visualProfileProvider()
        val splitPanels = GutterPanelSplitter.splitMergedPanels(
            bitmap = androidBitmap,
            panels = rawPanels,
            visualProfile = profile
        )
        val splitConfidences = splitPanels.map { sp ->
            rawPanels.indices.maxByOrNull { idx ->
                val a = rawPanels[idx].bounds
                val b = sp.bounds
                val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
                val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
                (w * h) / (b.width * b.height).coerceAtLeast(1e-5f)
            }?.let { panelConfidences.getOrElse(it) { 0.68f } } ?: 0.68f
        }

        val validatedPanels = CrossAgentValidator.validate(
            panels = splitPanels,
            panelConfidences = splitConfidences,
            bubbles = bubbles,
            visualProfile = profile,
            isRtl = isRtlProvider()
        )

        return validatedPanels to bubbles
    }

    /**
     * Refina las detecciones crudas con [ComicDetectionRefiner] y rescata globos de viñetas mudas con
     * [SilentPanelBubbleRescuer]. Si algo falla se devuelven las detecciones originales: el posproceso
     * nunca debe impedir abrir una página.
     */
    private suspend fun refineDetections(bitmap: Bitmap, raw: List<RawObjectDetection>): List<RawObjectDetection> {
        if (raw.isEmpty()) return raw
        return try {
            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()
            val boxes = raw.mapNotNull { det ->
                val label = det.label.lowercase()
                if (label != "panel" && label != "bubble") return@mapNotNull null
                val r = det.normalizedBox.clampUnit()
                DetectionBox(RectF(r.left * w, r.top * h, r.right * w, r.bottom * h), label, det.confidence)
            }
            val primary = boxes.filter {
                it.score >= (if (it.label == "panel") minPanelConfidence else minBubbleConfidence)
            }
            var refined = ComicDetectionRefiner.refine(primary, w, h, isRtlProvider())
            if (ocrEngine != null) {
                refined = SilentPanelBubbleRescuer.rescueSuspend(refined, boxes) { rect ->
                    extractBubbleText(bitmap, Rect(rect.left / w, rect.top / h, rect.right / w, rect.bottom / h).clampUnit())
                        ?: ""
                }
            }
            val out = ArrayList<RawObjectDetection>()
            refined.panels.forEach { out += RawObjectDetection(label = "panel", confidence = it.score, normalizedBox = it.rect.toNormalized(w, h)) }
            // Los globos rescatados ya fueron validados por OCR: no se descartan por confianza intermedia
            refined.bubbles.forEach {
                out += RawObjectDetection(
                    label = "bubble",
                    confidence = maxOf(it.score, minBubbleConfidence),
                    normalizedBox = it.rect.toNormalized(w, h)
                )
            }
            out
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("PageVisionAnalyzer", "Refinador falló; se usan las detecciones originales", t)
            raw
        }
    }

    private fun RectF.toNormalized(w: Float, h: Float): Rect =
        Rect(left / w, top / h, right / w, bottom / h).clampUnit()

    private fun polygonBounds(polygon: List<RawPoint>, fallback: Rect): Rect {
        var minX = 1f
        var minY = 1f
        var maxX = 0f
        var maxY = 0f
        for (pt in polygon) {
            if (pt.x < minX) minX = pt.x
            if (pt.y < minY) minY = pt.y
            if (pt.x > maxX) maxX = pt.x
            if (pt.y > maxY) maxY = pt.y
        }
        return if (maxX - minX > 0.01f && maxY - minY > 0.01f) {
            Rect(minX.coerceIn(0f, 1f), minY.coerceIn(0f, 1f), maxX.coerceIn(0f, 1f), maxY.coerceIn(0f, 1f))
        } else {
            fallback
        }
    }

    private fun deduplicateOverlappingBubbles(candidates: List<BubbleCandidate>): List<BubbleCandidate> {
        if (candidates.size <= 1) return candidates
        val sorted = candidates.sortedWith(
            compareBy<BubbleCandidate> { it.usedFallback }
                .thenByDescending { it.bubble.ocrText != null }
                .thenByDescending { it.bubble.confidence }
                .thenBy { it.bubble.bounds.width * it.bubble.bounds.height }
        )
        val kept = mutableListOf<BubbleCandidate>()
        for (cand in sorted) {
            val rect = cand.bubble.bounds
            val area = (rect.width * rect.height).coerceAtLeast(1e-6f)
            val overlapsExisting = kept.any { existing ->
                val er = existing.bubble.bounds
                val interW = (minOf(rect.right, er.right) - maxOf(rect.left, er.left)).coerceAtLeast(0f)
                val interH = (minOf(rect.bottom, er.bottom) - maxOf(rect.top, er.top)).coerceAtLeast(0f)
                val inter = interW * interH
                val minArea = minOf(area, (er.width * er.height).coerceAtLeast(1e-6f))
                inter / minArea >= 0.55f
            }
            if (!overlapsExisting) kept.add(cand)
        }
        return kept
    }

    private fun isValidBubbleSize(box: Rect): Boolean {
        val w = box.width
        val h = box.height
        return w >= MIN_BUBBLE_SIDE_RATIO &&
            h >= MIN_BUBBLE_SIDE_RATIO &&
            (w * h) >= MIN_BUBBLE_AREA_RATIO
    }

    /**
     * Descarta ruido del OCR y micro-alucinaciones de 1-2 glifos sueltos (como onomatopeyas
     * japonesas aisladas o trazos). Exige al menos 3 caracteres alfanuméricos o una palabra
     * corta de >= 2 letras ASCII/latinas (p. ej. "SÍ", "NO", "OK").
     */
    private fun hasMeaningfulGlyph(text: String): Boolean {
        val alnum = text.filter { it.isLetterOrDigit() }
        if (alnum.length >= 3) return true
        val latinLetters = alnum.count { it.code < 0x0370 && it.isLetter() }
        return latinLetters >= 2
    }

    private suspend fun extractBubbleText(
        bitmap: Bitmap,
        normalizedBox: Rect
    ): String? {
        val engine = ocrEngine ?: return null
        // Margen del 4%: una caja ajustada puede cortar el borde de letras y signos.
        val padX = normalizedBox.width * OCR_PAD
        val padY = normalizedBox.height * OCR_PAD
        val l = ((normalizedBox.left - padX) * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val t = ((normalizedBox.top - padY) * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val r = ((normalizedBox.right + padX) * bitmap.width).toInt().coerceIn(l + 1, bitmap.width)
        val b = ((normalizedBox.bottom + padY) * bitmap.height).toInt().coerceIn(t + 1, bitmap.height)
        val left = l
        val top = t
        val width = r - l
        val height = b - t

        if (width < 8 || height < 8) return null

        val crop = try {
            Bitmap.createBitmap(bitmap, left, top, width, height)
        } catch (e: Exception) {
            return null
        } catch (e: OutOfMemoryError) {
            return null
        }
        return try {
            engine.recognizeText(crop)?.trim()?.takeIf { hasMeaningfulGlyph(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null // un OCR fallido no debe impedir mostrar la página
        } finally {
            // createBitmap puede devolver el MISMO bitmap si el recorte es la imagen completa.
            if (crop !== bitmap) crop.recycle()
        }
    }

    private fun Rect.clampUnit(): Rect = Rect(
        left = left.coerceIn(0f, 1f),
        top = top.coerceIn(0f, 1f),
        right = right.coerceIn(0f, 1f),
        bottom = bottom.coerceIn(0f, 1f)
    )

    private fun Rect.toQuadPolygon(): List<RawPoint> = listOf(
        RawPoint(left, top),
        RawPoint(right, top),
        RawPoint(right, bottom),
        RawPoint(left, bottom)
    )
}

object BubbleContourExtractor {

    data class ContourResult(
        val polygon: List<RawPoint>,
        val usedFallback: Boolean
    )

    private const val WORK_SIDE = 320         // mayor resolución para curvas orgánicas y colas limpias
    private const val MAX_LEAK_BORDER = 0.26f // si toca >26% del borde recortado, se fugó al fondo/gutter
    private const val MIN_AREA = 0.16f        // región demasiado chica = falso positivo

    fun extractOrganicContour(
        bitmap: Bitmap,
        normalizedBox: Rect,
        rayCount: Int = 64
    ): List<RawPoint> = extractOrganicContourWithMeta(bitmap, normalizedBox, rayCount).polygon

    fun extractOrganicContourWithMeta(
        bitmap: Bitmap,
        normalizedBox: Rect,
        rayCount: Int = 64,
        visualProfile: ComicVisualProfile = ComicVisualProfile.DEFAULT
    ): ContourResult = try {
        val primary = extractOrganicContourUnsafe(bitmap, normalizedBox, rayCount, visualProfile, seedRank = 0)
        if (!primary.usedFallback) {
            primary
        } else {
            // Globos de fondo no blanco (amarillo, naranja, celeste, oscuro...): el umbral de brillo falla.
            // Se prueban hasta 3 colores dominantes del centro como "color del globo" y se conserva la
            // mayor región válida. El método por brillo no se toca: esto solo corre cuando ya había fallado.
            var best: ContourResult? = null
            var bestArea = 0f
            for (rank in 1..3) {
                val candidate = try {
                    extractOrganicContourUnsafe(bitmap, normalizedBox, rayCount, visualProfile, seedRank = rank)
                } catch (e: Exception) {
                    continue
                }
                if (!candidate.usedFallback) {
                    val area = polygonArea(candidate.polygon)
                    if (area > bestArea) {
                        best = candidate
                        bestArea = area
                    }
                }
            }
            best ?: primary
        }
    } catch (t: Throwable) {
        // Recorte fuera de rango, falta de memoria, etc.: el globo se conserva con su elipse de respaldo.
        ContourResult(normalizedBox.toFallbackEllipse(rayCount), usedFallback = true)
    }

    private fun extractOrganicContourUnsafe(
        bitmap: Bitmap,
        normalizedBox: Rect,
        rayCount: Int,
        visualProfile: ComicVisualProfile,
        seedRank: Int
    ): ContourResult {
        val fallback = ContourResult(normalizedBox.toFallbackEllipse(rayCount), usedFallback = true)
        val bw = bitmap.width
        val bh = bitmap.height

        val boxW = (normalizedBox.right - normalizedBox.left) * bw
        val boxH = (normalizedBox.bottom - normalizedBox.top) * bh
        // Margen proporcional (10% del lado menor, hasta 48px) para capturar globos que sobresalen del panel o box
        val pad = (0.10f * kotlin.math.min(boxW, boxH)).toInt().coerceIn(8, 48)
        val left = ((normalizedBox.left * bw).toInt() - pad).coerceIn(0, bw - 1)
        val top = ((normalizedBox.top * bh).toInt() - pad).coerceIn(0, bh - 1)
        val right = ((normalizedBox.right * bw).toInt() + pad).coerceIn(left + 1, bw)
        val bottom = ((normalizedBox.bottom * bh).toInt() + pad).coerceIn(top + 1, bh)
        val cw = right - left
        val ch = bottom - top
        if (cw < 12 || ch < 12) return fallback

        val k = kotlin.math.min(1f, WORK_SIDE.toFloat() / max(cw, ch).toFloat())
        val sw = max(12, (cw * k).toInt())
        val sh = max(12, (ch * k).toInt())
        val n = sw * sh

        val px = IntArray(n)
        val crop = Bitmap.createBitmap(bitmap, left, top, cw, ch)
        val small = Bitmap.createScaledBitmap(crop, sw, sh, true)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== crop) small.recycle()
        if (crop !== bitmap) crop.recycle()

        val g = FloatArray(n) { pixelLuma(px[it]) }

        // 1. Blanco interior del globo (percentil 90 del núcleo central) usando FloatArray primitivo
        val cx0 = (sw * 0.28f).toInt(); val cx1 = (sw * 0.72f).toInt()
        val cy0 = (sh * 0.28f).toInt(); val cy1 = (sh * 0.72f).toInt()
        val centerCount = (cx1 - cx0).coerceAtLeast(0) * (cy1 - cy0).coerceAtLeast(0)
        if (centerCount == 0) return fallback
        val center = FloatArray(centerCount)
        var cIdx = 0
        for (y in cy0 until cy1) {
            val rowOffset = y * sw
            for (x in cx0 until cx1) {
                center[cIdx++] = g[rowOffset + x]
            }
        }
        java.util.Arrays.sort(center)
        val whiteRef = center[(centerCount * 0.90f).toInt().coerceAtMost(centerCount - 1)]
        val isFullColor = visualProfile.colorMode == ComicColorMode.FULL_COLOR
        val lumaFloor = if (isFullColor) 140f else 165f
        val lumaDrop = if (isFullColor) 28f else 24f
        val whiteThreshold = max(lumaFloor, whiteRef - lumaDrop)
        val bright: BooleanArray = if (seedRank == 0) {
            BooleanArray(n) { g[it] >= whiteThreshold }.also {
                // Un borde de viñeta (línea oscura que cruza todo el recorte) partía el globo en dos y se
                // conservaba solo una mitad: se "puentea" cuando ambos lados son claros.
                bridgePanelBorders(it, g, sw, sh)
            }
        } else {
            colorSimilarMask(px, sw, sh, seedRank) ?: return fallback
        }

        // 2. Componente conectada (4-vecinos) que más cubre el centro del box
        val label = IntArray(n)
        val queue = IntArray(n)
        val sx0 = (sw * 0.30f).toInt(); val sx1 = (sw * 0.70f).toInt()
        val sy0 = (sh * 0.30f).toInt(); val sy1 = (sh * 0.70f).toInt()
        var bestLabel = 0
        var bestSeeds = 0
        var nextLabel = 0
        for (start in 0 until n) {
            if (!bright[start] || label[start] != 0) continue
            nextLabel++
            var head = 0
            var tail = 0
            queue[tail++] = start
            label[start] = nextLabel
            var seeds = 0
            while (head < tail) {
                val p = queue[head++]
                val x = p % sw
                val y = p / sw
                if (x in sx0 until sx1 && y in sy0 until sy1) seeds++
                if (x > 0 && bright[p - 1] && label[p - 1] == 0) { label[p - 1] = nextLabel; queue[tail++] = p - 1 }
                if (x < sw - 1 && bright[p + 1] && label[p + 1] == 0) { label[p + 1] = nextLabel; queue[tail++] = p + 1 }
                if (y > 0 && bright[p - sw] && label[p - sw] == 0) { label[p - sw] = nextLabel; queue[tail++] = p - sw }
                if (y < sh - 1 && bright[p + sw] && label[p + sw] == 0) { label[p + sw] = nextLabel; queue[tail++] = p + sw }
            }
            if (seeds > bestSeeds) {
                bestSeeds = seeds
                bestLabel = nextLabel
            }
        }
        if (bestLabel == 0) return fallback

        // 3. Rellenar huecos internos (letras, signos, tramas)
        val outside = BooleanArray(n)
        var head = 0
        var tail = 0
        fun seedOutside(p: Int) {
            if (label[p] != bestLabel && !outside[p]) {
                outside[p] = true
                queue[tail++] = p
            }
        }
        for (x in 0 until sw) { seedOutside(x); seedOutside((sh - 1) * sw + x) }
        for (y in 0 until sh) { seedOutside(y * sw); seedOutside(y * sw + sw - 1) }
        while (head < tail) {
            val p = queue[head++]
            val x = p % sw
            val y = p / sw
            if (x > 0) seedOutside(p - 1)
            if (x < sw - 1) seedOutside(p + 1)
            if (y > 0) seedOutside(p - sw)
            if (y < sh - 1) seedOutside(p + sw)
        }

        var area = 0
        for (i in 0 until n) if (!outside[i]) area++
        if (area < MIN_AREA * n) return fallback

        var borderFilled = 0
        for (x in 0 until sw) {
            if (!outside[x]) borderFilled++
            if (!outside[(sh - 1) * sw + x]) borderFilled++
        }
        for (y in 0 until sh) {
            if (!outside[y * sw]) borderFilled++
            if (!outside[y * sw + sw - 1]) borderFilled++
        }
        val perimeter = 2 * (sw + sh)
        val maxLeakRatio = if (visualProfile.gutterTheme == GutterTheme.DARK_BLEED) 0.32f else MAX_LEAK_BORDER
        if (borderFilled > maxLeakRatio * perimeter) return fallback
        if (area > 0.85f * n && borderFilled > 0.14f * perimeter) return fallback

        // 4. Absorber SOLO el trazo negro de tinta pegado al borde del globo blanco.
        // Usamos conectividad de 4-vecinos y máximo 3 pasos para que la línea negra incluya
        // el borde exterior sin saltarse a globos adyacentes ni arrastrar el fondo.
        val inkThreshold = minOf(145f, whiteThreshold - 35f)
        val mask = BooleanArray(n) { !outside[it] }
        val dist = IntArray(n) { if (mask[it]) 0 else -1 }
        head = 0
        tail = 0
        for (i in 0 until n) {
            if (mask[i]) queue[tail++] = i
        }
        val maxInkSteps = max(2, (kotlin.math.min(sw, sh) * 0.022f).toInt().coerceAtMost(4))
        val dx4 = intArrayOf(-1, 1, 0, 0)
        val dy4 = intArrayOf(0, 0, -1, 1)

        while (head < tail) {
            val p = queue[head++]
            val d = dist[p]
            if (d >= maxInkSteps) continue
            val x = p % sw
            val y = p / sw
            for (dir in 0 until 4) {
                val nx = x + dx4[dir]
                val ny = y + dy4[dir]
                if (nx !in 1 until (sw - 1) || ny !in 1 until (sh - 1)) continue
                val np = ny * sw + nx
                if (dist[np] == -1 && g[np] < inkThreshold) {
                    dist[np] = d + 1
                    mask[np] = true
                    queue[tail++] = np
                }
            }
        }

        // Cierre morfológico suave (1 px) + 1 dilatación externa mínima para cubrir el borde anti-aliased
        // de la línea negra sin dejar halo gris/blanco alrededor.
        val closed = dilateOnce(closeMask(mask, sw, sh), sw, sh)

        // 5. Rastreo exacto de frontera exterior (Moore-Neighbor tracing) sobre buffers primitivos
        val boundary = traceOuterBoundary(closed, sw, sh)
        if (boundary.size < 6) return fallback

        // 6. Simplificación Douglas-Peucker cerrada (epsilon 0.55 px -> forma fiel y limpia)
        val simplified = simplifyClosedPolygon(boundary, epsilon = 0.55f)
        if (simplified.size < 4) return fallback

        val invK = 1f / k
        val invBw = 1f / bw
        val invBh = 1f / bh
        return ContourResult(
            polygon = List(simplified.size) { i ->
                RawPoint(
                    x = ((left + (simplified.x[i] + 0.5f) * invK) * invBw).coerceIn(0f, 1f),
                    y = ((top + (simplified.y[i] + 0.5f) * invK) * invBh).coerceIn(0f, 1f)
                )
            },
            usedFallback = false
        )
    }

    private const val DARK_LINE_LUMA = 110f      // píxel "de tinta" para detectar bordes de viñeta
    private const val LINE_COVERAGE = 0.90f       // la línea debe cruzar >= 90% del recorte (un globo no lo hace)
    private const val MAX_LINE_PX = 6             // grosor máximo de línea a puentear (escala de trabajo)
    private const val COLOR_MIN_SHARE = 0.04f     // un color debe cubrir >= 4% del centro para ser semilla

    /**
     * Bordes de viñeta que cruzan el recorte de lado a lado: si los píxeles de ambos lados de la línea son
     * claros, la línea se considera parte del interior del globo. Medido: 0% -> 85% de globos cortados
     * por un borde recuperados, sin cambios en globos normales.
     */
    private fun bridgePanelBorders(bright: BooleanArray, g: FloatArray, w: Int, h: Int) {
        val src = bright.copyOf()
        val rowDark = BooleanArray(h) { y ->
            var c = 0
            for (x in 0 until w) if (g[y * w + x] < DARK_LINE_LUMA) c++
            c >= LINE_COVERAGE * w
        }
        var y = 0
        while (y < h) {
            if (!rowDark[y]) { y++; continue }
            val y0 = y
            while (y < h && rowDark[y]) y++
            val y1 = y - 1
            if (y1 - y0 + 1 <= MAX_LINE_PX && y0 >= 1 && y1 <= h - 2) {
                for (x in 0 until w) {
                    if (src[(y0 - 1) * w + x] && src[(y1 + 1) * w + x]) {
                        for (yy in y0..y1) bright[yy * w + x] = true
                    }
                }
            }
        }
        val colDark = BooleanArray(w) { x ->
            var c = 0
            for (yy in 0 until h) if (g[yy * w + x] < DARK_LINE_LUMA) c++
            c >= LINE_COVERAGE * h
        }
        var x = 0
        while (x < w) {
            if (!colDark[x]) { x++; continue }
            val x0 = x
            while (x < w && colDark[x]) x++
            val x1 = x - 1
            if (x1 - x0 + 1 <= MAX_LINE_PX && x0 >= 1 && x1 <= w - 2) {
                for (yy in 0 until h) {
                    if (src[yy * w + x0 - 1] && src[yy * w + x1 + 1]) {
                        for (xx in x0..x1) bright[yy * w + xx] = true
                    }
                }
            }
        }
    }

    /**
     * Máscara de "color del globo": toma el [rank]-ésimo color más frecuente del núcleo central
     * (histograma 16x16x16) como semilla y marca los píxeles a distancia RGB <= tolerancia.
     * Funciona con cualquier fondo (amarillo, naranja, celeste, oscuro con texto claro).
     */
    private fun colorSimilarMask(px: IntArray, sw: Int, sh: Int, rank: Int): BooleanArray? {
        val cx0 = (sw * 0.28f).toInt(); val cx1 = (sw * 0.72f).toInt()
        val cy0 = (sh * 0.28f).toInt(); val cy1 = (sh * 0.72f).toInt()
        val total = (cx1 - cx0) * (cy1 - cy0)
        if (total <= 0) return null
        fun key(c: Int) = ((AndroidColor.red(c) shr 4) shl 8) or ((AndroidColor.green(c) shr 4) shl 4) or (AndroidColor.blue(c) shr 4)

        val hist = IntArray(4096)
        for (y in cy0 until cy1) for (x in cx0 until cx1) hist[key(px[y * sw + x])]++
        val taken = BooleanArray(4096)
        var bin = -1
        repeat(rank) {
            var bi = -1
            var bc = -1
            for (i in 0 until 4096) if (!taken[i] && hist[i] > bc) { bc = hist[i]; bi = i }
            taken[bi] = true
            bin = bi
        }
        if (bin < 0 || hist[bin] < COLOR_MIN_SHARE * total) return null

        var sr = 0L; var sg = 0L; var sb = 0L; var cnt = 0
        for (y in cy0 until cy1) for (x in cx0 until cx1) {
            val c = px[y * sw + x]
            if (key(c) == bin) { sr += AndroidColor.red(c); sg += AndroidColor.green(c); sb += AndroidColor.blue(c); cnt++ }
        }
        if (cnt == 0) return null
        val r0 = sr.toFloat() / cnt; val g0 = sg.toFloat() / cnt; val b0 = sb.toFloat() / cnt

        // Ruido propio del color (JPEG, tramas): mediana de distancias cercanas al color semilla
        val near = FloatArray(total)
        var nn = 0
        for (y in cy0 until cy1) for (x in cx0 until cx1) {
            val c = px[y * sw + x]
            val dr = AndroidColor.red(c) - r0; val dg = AndroidColor.green(c) - g0; val db = AndroidColor.blue(c) - b0
            val d = kotlin.math.sqrt(dr * dr + dg * dg + db * db)
            if (d < 60f) near[nn++] = d
        }
        val noise = if (nn == 0) 10f else near.copyOf(nn).also { java.util.Arrays.sort(it) }[nn / 2]
        val tol = kotlin.math.min(72f, 44f + 1.6f * noise)
        val tol2 = tol * tol
        return BooleanArray(sw * sh) { i ->
            val c = px[i]
            val dr = AndroidColor.red(c) - r0; val dg = AndroidColor.green(c) - g0; val db = AndroidColor.blue(c) - b0
            dr * dr + dg * dg + db * db <= tol2
        }
    }

    private fun polygonArea(poly: List<RawPoint>): Float {
        var a = 0f
        for (i in poly.indices) {
            val p = poly[i]
            val q = poly[(i + 1) % poly.size]
            a += p.x * q.y - q.x * p.y
        }
        return kotlin.math.abs(a) * 0.5f
    }

    private class FloatPointList(initialCapacity: Int = 256) {
        var x = FloatArray(initialCapacity)
            private set
        var y = FloatArray(initialCapacity)
            private set
        var size = 0
            private set

        fun add(px: Float, py: Float) {
            if (size == x.size) {
                val nextCap = x.size * 2
                x = x.copyOf(nextCap)
                y = y.copyOf(nextCap)
            }
            x[size] = px
            y[size] = py
            size++
        }
    }

    private fun dilateOnce(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val dil = src.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                if (src[i]) {
                    dil[i - w] = true
                    dil[i - 1] = true; dil[i + 1] = true
                    dil[i + w] = true
                }
            }
        }
        return dil
    }

    private fun closeMask(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val dil = src.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                if (src[i]) {
                    dil[i - w - 1] = true; dil[i - w] = true; dil[i - w + 1] = true
                    dil[i - 1] = true;                        dil[i + 1] = true
                    dil[i + w - 1] = true; dil[i + w] = true; dil[i + w + 1] = true
                }
            }
        }
        val ero = BooleanArray(src.size)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                if (dil[i - w - 1] && dil[i - w] && dil[i - w + 1] &&
                    dil[i - 1] && dil[i] && dil[i + 1] &&
                    dil[i + w - 1] && dil[i + w] && dil[i + w + 1]
                ) {
                    ero[i] = true
                }
            }
        }
        return ero
    }

    private fun traceOuterBoundary(mask: BooleanArray, w: Int, h: Int): FloatPointList {
        var startX = -1
        var startY = -1
        outer@ for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                if (mask[row + x]) {
                    startX = x
                    startY = y
                    break@outer
                }
            }
        }
        val points = FloatPointList(256)
        if (startX == -1) return points

        val nxOff = intArrayOf(-1, -1, 0, 1, 1, 1, 0, -1)
        val nyOff = intArrayOf(0, -1, -1, -1, 0, 1, 1, 1)

        var cx = startX
        var cy = startY
        var enterDir = 0
        val maxSteps = w * h * 2
        var steps = 0

        while (steps++ < maxSteps) {
            points.add(cx.toFloat(), cy.toFloat())
            var foundNext = false
            for (k in 0 until 8) {
                val dir = (enterDir + k) % 8
                val tx = cx + nxOff[dir]
                val ty = cy + nyOff[dir]
                if (tx in 0 until w && ty in 0 until h && mask[ty * w + tx]) {
                    enterDir = (dir + 6) % 8
                    cx = tx
                    cy = ty
                    foundNext = true
                    break
                }
            }
            if (!foundNext) break
            if (cx == startX && cy == startY && points.size > 4) break
        }
        return points
    }

    private fun simplifyClosedPolygon(
        pts: FloatPointList,
        epsilon: Float
    ): FloatPointList {
        if (pts.size <= 6) return pts
        var idxA = 0
        var idxB = pts.size / 2
        var maxDistSq = -1f
        val step = max(1, pts.size / 32)
        for (i in 0 until pts.size step step) {
            val xi = pts.x[i]
            val yi = pts.y[i]
            for (j in i + 1 until pts.size step step) {
                val dx = xi - pts.x[j]
                val dy = yi - pts.y[j]
                val d2 = dx * dx + dy * dy
                if (d2 > maxDistSq) {
                    maxDistSq = d2
                    idxA = i
                    idxB = j
                }
            }
        }
        if (idxA > idxB) {
            val tmp = idxA; idxA = idxB; idxB = tmp
        }

        val arc1Len = idxB - idxA + 1
        val arc1X = FloatArray(arc1Len)
        val arc1Y = FloatArray(arc1Len)
        System.arraycopy(pts.x, idxA, arc1X, 0, arc1Len)
        System.arraycopy(pts.y, idxA, arc1Y, 0, arc1Len)

        val tailLen = pts.size - idxB
        val headLen = idxA + 1
        val arc2Len = tailLen + headLen
        val arc2X = FloatArray(arc2Len)
        val arc2Y = FloatArray(arc2Len)
        System.arraycopy(pts.x, idxB, arc2X, 0, tailLen)
        System.arraycopy(pts.x, 0, arc2X, tailLen, headLen)
        System.arraycopy(pts.y, idxB, arc2Y, 0, tailLen)
        System.arraycopy(pts.y, 0, arc2Y, tailLen, headLen)

        val keep1 = BooleanArray(arc1Len)
        val keep2 = BooleanArray(arc2Len)
        rdpMark(arc1X, arc1Y, 0, arc1Len - 1, epsilon, keep1)
        rdpMark(arc2X, arc2Y, 0, arc2Len - 1, epsilon, keep2)

        val merged = FloatPointList(64)
        for (i in 0 until arc1Len - 1) {
            if (keep1[i]) merged.add(arc1X[i], arc1Y[i])
        }
        for (i in 0 until arc2Len - 1) {
            if (keep2[i]) merged.add(arc2X[i], arc2Y[i])
        }
        return merged
    }

    private fun rdpMark(
        xs: FloatArray,
        ys: FloatArray,
        start: Int,
        end: Int,
        epsilon: Float,
        keep: BooleanArray
    ) {
        if (end - start < 2) {
            for (i in start..end) keep[i] = true
            return
        }
        var maxDist = 0f
        var index = start
        val ax = xs[start]
        val ay = ys[start]
        val bx = xs[end]
        val by = ys[end]
        for (i in start + 1 until end) {
            val d = perpendicularDistance(xs[i], ys[i], ax, ay, bx, by)
            if (d > maxDist) {
                maxDist = d
                index = i
            }
        }
        if (maxDist > epsilon) {
            rdpMark(xs, ys, start, index, epsilon, keep)
            rdpMark(xs, ys, index, end, epsilon, keep)
        } else {
            keep[start] = true
            keep[end] = true
        }
    }

    private fun perpendicularDistance(
        px: Float,
        py: Float,
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float
    ): Float {
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6f) {
            val dxp = px - ax
            val dyp = py - ay
            return kotlin.math.sqrt(dxp * dxp + dyp * dyp)
        }
        val num = kotlin.math.abs(dy * px - dx * py + bx * ay - by * ax)
        return num / kotlin.math.sqrt(lenSq)
    }

    private fun pixelLuma(color: Int): Float {
        val r = (color ushr 16) and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = color and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    private fun Rect.toFallbackEllipse(segments: Int): List<RawPoint> {
        val cx = center.x
        val cy = center.y
        val rx = width / 2f * 0.92f
        val ry = height / 2f * 0.92f
        return (0 until segments).map { i ->
            val angle = (2.0 * PI * i) / segments
            RawPoint(
                x = (cx + cos(angle).toFloat() * rx).coerceIn(0f, 1f),
                y = (cy + sin(angle).toFloat() * ry).coerceIn(0f, 1f)
            )
        }
    }
}
