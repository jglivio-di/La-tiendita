package com.thehub.reader.vision

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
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

private const val OCR_PAD = 0.03f
private const val MIN_BUBBLE_AREA_RATIO = 0.0055f
private const val MIN_BUBBLE_SIDE_RATIO = 0.032f

class LocalPageVisionAnalyzer(
    private val detector: ComicObjectDetector,
    private val ocrEngine: BubbleOcrEngine? = null,
    private val minPanelConfidence: Float = 0.45f,
    private val minBubbleConfidence: Float = 0.55f,
    /** Con OCR activo, un globo sin texto solo se acepta si el detector está MUY seguro y tiene buen tamaño. */
    private val minConfidenceWithoutText: Float = 0.85f
) : PageVisionAnalyzer, Closeable {

    override fun close() {
        (detector as? Closeable)?.close()
        (ocrEngine as? Closeable)?.close()
    }

    override suspend fun analyzePage(
        pageIndex: Int,
        bitmap: ImageBitmap
    ): Pair<List<DetectedPanel>, List<DetectedBubble>> {
        val androidBitmap = bitmap.asAndroidBitmap()
        val rawDetections = detector.detectObjects(androidBitmap)

        val panels = rawDetections
            .filter { it.label.equals("panel", ignoreCase = true) && it.confidence >= minPanelConfidence }
            .mapIndexed { idx, det ->
                val clamped = det.normalizedBox.clampUnit()
                DetectedPanel(
                    id = idx + 1,
                    bounds = clamped,
                    polygon = clamped.toQuadPolygon()
                )
            }

        // Orden correcto: detectar -> filtrar mini-detecciones -> contorno -> separar globos pegados -> OCR.
        val detectedBubbles = rawDetections
            .filter { det ->
                if (!det.label.equals("bubble", ignoreCase = true) || det.confidence < minBubbleConfidence) {
                    return@filter false
                }
                val box = det.normalizedBox.clampUnit()
                isValidBubbleSize(box)
            }
            .mapIndexed { idx, det ->
                val clamped = det.normalizedBox.clampUnit()
                DetectedBubble(
                    id = idx + 1,
                    bounds = clamped,
                    polygon = BubbleContourExtractor.extractOrganicContour(
                        bitmap = androidBitmap,
                        normalizedBox = clamped
                    ),
                    ocrText = null,
                    confidence = det.confidence
                )
            }

        val splitBubbles = detectedBubbles
            .flatMap { BubbleSplitter.splitIfMerged(it) }
            .filter { isValidBubbleSize(it.bounds) }
            .mapIndexed { idx, bubble -> bubble.copy(id = idx + 1) }

        val bubbles = if (ocrEngine == null) {
            splitBubbles
        } else {
            coroutineScope {
                splitBubbles
                    .map { bubble ->
                        async { bubble.copy(ocrText = extractBubbleText(androidBitmap, bubble.bounds)) }
                    }
                    .awaitAll()
                    // Falsos positivos / onomatopeyas sueltas: sin texto válido y sin alta confianza + tamaño.
                    .filter { bubble ->
                        bubble.ocrText != null ||
                            (bubble.confidence >= minConfidenceWithoutText &&
                                (bubble.bounds.width * bubble.bounds.height) >= MIN_BUBBLE_AREA_RATIO * 2.5f)
                    }
            }
        }

        return panels to bubbles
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

        val crop = Bitmap.createBitmap(bitmap, left, top, width, height)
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

    private const val WORK_SIDE = 240         // alta resolución para fidelidad de contorno y cola
    private const val MAX_LEAK_BORDER = 0.32f // si toca >32% del borde recortado, se fugó al fondo/gutter
    private const val MIN_AREA = 0.16f        // región demasiado chica = falso positivo

    /**
     * Trazado exacto del contorno exterior del globo de diálogo:
     *  1. Recorta el box con margen moderado (6%) evitando invadir la calle blanca entre viñetas.
     *  2. Detecta el interior claro del globo (componente conectada central) y rellena el texto.
     *  3. Expande la máscara SOLO sobre el trazo negro de tinta adyacente al blanco del globo
     *     (sin saltar a otros globos cercanos ni a bordes de viñeta), y realiza una dilatación
     *     mínima de 1 px para incluir el borde exterior anti-aliased de la tinta negra.
     *  4. Extrae el contorno exterior mediante Moore-Neighbor tracing + Douglas-Peucker fino.
     */
    fun extractOrganicContour(
        bitmap: Bitmap,
        normalizedBox: Rect,
        rayCount: Int = 64
    ): List<RawPoint> {
        val fallback = normalizedBox.toFallbackEllipse(rayCount)
        val bw = bitmap.width
        val bh = bitmap.height

        val boxW = (normalizedBox.right - normalizedBox.left) * bw
        val boxH = (normalizedBox.bottom - normalizedBox.top) * bh
        // Margen acotado (6% del lado menor, máx 18px) para no tocar calles blancas ni globos vecinos
        val pad = (0.06f * kotlin.math.min(boxW, boxH)).toInt().coerceIn(3, 18)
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

        // 1. Blanco interior del globo (percentil 88 del centro)
        val cx0 = (sw * 0.24f).toInt(); val cx1 = (sw * 0.76f).toInt()
        val cy0 = (sh * 0.24f).toInt(); val cy1 = (sh * 0.76f).toInt()
        val center = ArrayList<Float>((cx1 - cx0) * (cy1 - cy0))
        for (y in cy0 until cy1) for (x in cx0 until cx1) center.add(g[y * sw + x])
        if (center.isEmpty()) return fallback
        center.sort()
        val whiteRef = center[(center.size * 0.88f).toInt().coerceAtMost(center.size - 1)]
        val whiteThreshold = max(145f, whiteRef - 32f)
        val bright = BooleanArray(n) { g[it] >= whiteThreshold }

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
        if (borderFilled > MAX_LEAK_BORDER * (2 * (sw + sh))) return fallback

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

        // 5. Rastreo exacto de frontera exterior (Moore-Neighbor tracing)
        val boundary = traceOuterBoundary(closed, sw, sh)
        if (boundary.size < 6) return fallback

        // 6. Simplificación Douglas-Peucker cerrada (epsilon 0.55 px -> forma fiel y limpia)
        val simplified = simplifyClosedPolygon(boundary, epsilon = 0.55f)
        if (simplified.size < 4) return fallback

        return simplified.map { (pxCoord, pyCoord) ->
            RawPoint(
                x = ((left + (pxCoord + 0.5f) / k) / bw).coerceIn(0f, 1f),
                y = ((top + (pyCoord + 0.5f) / k) / bh).coerceIn(0f, 1f)
            )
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

    private fun traceOuterBoundary(mask: BooleanArray, w: Int, h: Int): List<Pair<Float, Float>> {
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
        if (startX == -1) return emptyList()

        val nxOff = intArrayOf(-1, -1, 0, 1, 1, 1, 0, -1)
        val nyOff = intArrayOf(0, -1, -1, -1, 0, 1, 1, 1)

        val points = ArrayList<Pair<Float, Float>>(256)
        var cx = startX
        var cy = startY
        var enterDir = 0
        val maxSteps = w * h * 2
        var steps = 0

        while (steps++ < maxSteps) {
            points.add(cx.toFloat() to cy.toFloat())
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
        pts: List<Pair<Float, Float>>,
        epsilon: Float
    ): List<Pair<Float, Float>> {
        if (pts.size <= 6) return pts
        var idxA = 0
        var idxB = pts.size / 2
        var maxDistSq = -1f
        val step = max(1, pts.size / 32)
        for (i in pts.indices step step) {
            for (j in i + 1 until pts.size step step) {
                val dx = pts[i].first - pts[j].first
                val dy = pts[i].second - pts[j].second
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
        val arc1 = pts.subList(idxA, idxB + 1)
        val arc2 = ArrayList<Pair<Float, Float>>(pts.size - (idxB - idxA) + 1).apply {
            addAll(pts.subList(idxB, pts.size))
            addAll(pts.subList(0, idxA + 1))
        }
        val s1 = rdpOpen(arc1, epsilon)
        val s2 = rdpOpen(arc2, epsilon)
        val merged = ArrayList<Pair<Float, Float>>(s1.size + s2.size)
        merged.addAll(s1.dropLast(1))
        merged.addAll(s2.dropLast(1))
        return merged
    }

    private fun rdpOpen(pts: List<Pair<Float, Float>>, epsilon: Float): List<Pair<Float, Float>> {
        if (pts.size < 3) return pts
        var maxDist = 0f
        var index = 0
        val end = pts.size - 1
        for (i in 1 until end) {
            val d = perpendicularDistance(pts[i], pts[0], pts[end])
            if (d > maxDist) {
                maxDist = d
                index = i
            }
        }
        return if (maxDist > epsilon) {
            val left = rdpOpen(pts.subList(0, index + 1), epsilon)
            val right = rdpOpen(pts.subList(index, end + 1), epsilon)
            left.dropLast(1) + right
        } else {
            listOf(pts[0], pts[end])
        }
    }

    private fun perpendicularDistance(
        p: Pair<Float, Float>,
        a: Pair<Float, Float>,
        b: Pair<Float, Float>
    ): Float {
        val dx = b.first - a.first
        val dy = b.second - a.second
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6f) {
            val px = p.first - a.first
            val py = p.second - a.second
            return kotlin.math.sqrt(px * px + py * py)
        }
        val num = kotlin.math.abs(dy * p.first - dx * p.second + b.first * a.second - b.second * a.first)
        return num / kotlin.math.sqrt(lenSq)
    }

    private fun pixelLuma(color: Int): Float {
        val r = AndroidColor.red(color)
        val g = AndroidColor.green(color)
        val b = AndroidColor.blue(color)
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
