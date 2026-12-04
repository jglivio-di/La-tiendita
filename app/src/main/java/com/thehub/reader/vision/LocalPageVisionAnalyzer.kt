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

private const val OCR_PAD = 0.04f
private const val MIN_BUBBLE_AREA_RATIO = 0.0045f
private const val MIN_BUBBLE_SIDE_RATIO = 0.028f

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

    private const val WORK_SIDE = 128         // mayor resolución para no perder el trazo negro fino
    private const val MAX_LEAK_BORDER = 0.45f // si la región toca más del 45% del borde, es fuga al fondo
    private const val MIN_AREA = 0.20f        // región demasiado chica = no es el globo

    /**
     * Contorno del globo por segmentación local (reemplaza el muestreo radial de afuera hacia adentro,
     * que se pegaba a fondos claros y producía bordes dentados o desplazados):
     *  1. Recorte del box (con 3% de margen) reducido a ~96 px.
     *  2. Umbral relativo al blanco del propio globo (percentil 90 del centro).
     *  3. Componente clara conectada que más cubre el centro; se rellenan los huecos (texto).
     *  4. Polígono radial desde el centroide, con mediana para quitar colas finas.
     * Si la región es dudosa (muy chica o se fuga al fondo) devuelve la elipse del box.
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
        val pad = (0.08f * max(boxW, boxH)).toInt()
        val left = ((normalizedBox.left * bw).toInt() - pad).coerceIn(0, bw - 1)
        val top = ((normalizedBox.top * bh).toInt() - pad).coerceIn(0, bh - 1)
        val right = ((normalizedBox.right * bw).toInt() + pad).coerceIn(left + 1, bw)
        val bottom = ((normalizedBox.bottom * bh).toInt() + pad).coerceIn(top + 1, bh)
        val cw = right - left
        val ch = bottom - top
        if (cw < 12 || ch < 12) return fallback

        val k = kotlin.math.min(1f, WORK_SIDE.toFloat() / max(cw, ch).toFloat())
        val sw = max(8, (cw * k).toInt())
        val sh = max(8, (ch * k).toInt())
        val n = sw * sh

        val px = IntArray(n)
        val crop = Bitmap.createBitmap(bitmap, left, top, cw, ch)
        val small = Bitmap.createScaledBitmap(crop, sw, sh, true)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== crop) small.recycle()
        if (crop !== bitmap) crop.recycle()

        val g = FloatArray(n) { pixelLuma(px[it]) }

        // Umbral relativo al blanco del globo (percentil 90 del 60% central)
        val cx0 = (sw * 0.2f).toInt(); val cx1 = (sw * 0.8f).toInt()
        val cy0 = (sh * 0.2f).toInt(); val cy1 = (sh * 0.8f).toInt()
        val center = ArrayList<Float>((cx1 - cx0) * (cy1 - cy0))
        for (y in cy0 until cy1) for (x in cx0 until cx1) center.add(g[y * sw + x])
        if (center.isEmpty()) return fallback
        center.sort()
        val ref = center[(center.size * 0.9f).toInt().coerceAtMost(center.size - 1)]
        val threshold = max(120f, ref - 45f)
        val bright = BooleanArray(n) { g[it] >= threshold }

        // Componentes conectadas (4-vecinos); gana la que más cubre el 50% central
        val label = IntArray(n)
        val queue = IntArray(n)
        val sx0 = (sw * 0.25f).toInt(); val sx1 = (sw * 0.75f).toInt()
        val sy0 = (sh * 0.25f).toInt(); val sy1 = (sh * 0.75f).toInt()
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

        // Rellenar huecos (texto, ornamentos): lo no alcanzable desde el borde sin cruzar la región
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
        var sumX = 0f
        var sumY = 0f
        for (i in 0 until n) {
            if (!outside[i]) {
                area++
                sumX += (i % sw)
                sumY += (i / sw)
            }
        }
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

        // Dilatación morfológica (4 pasadas con 8-vecinos) para absorber todo el trazo negro
        // exterior del globo y respetar su contorno dibujado completo.
        var mask = BooleanArray(n) { !outside[it] }
        repeat(4) {
            val dilated = mask.copyOf()
            for (y in 1 until sh - 1) {
                val row = y * sw
                for (x in 1 until sw - 1) {
                    val idx = row + x
                    if (mask[idx]) {
                        dilated[idx - sw - 1] = true; dilated[idx - sw] = true; dilated[idx - sw + 1] = true
                        dilated[idx - 1] = true;                                dilated[idx + 1] = true
                        dilated[idx + sw - 1] = true; dilated[idx + sw] = true; dilated[idx + sw + 1] = true
                    }
                }
            }
            mask = dilated
        }

        val cx = sumX / area
        val cy = sumY / area

        // Polígono radial sobre la máscara dilatada (incluye el borde negro de tinta)
        val radii = FloatArray(rayCount)
        for (i in 0 until rayCount) {
            val angle = 2.0 * PI * i / rayCount
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            var d = 0f
            var gap = 0
            var best = 0f
            while (true) {
                d += 0.5f
                val x = (cx + cosA * d).toInt()
                val y = (cy + sinA * d).toInt()
                if (x < 0 || y < 0 || x >= sw || y >= sh) break
                if (mask[y * sw + x]) {
                    best = d
                    gap = 0
                } else {
                    gap++
                    if (gap > 3) break
                }
            }
            radii[i] = best
        }

        // Envolvente exterior local (máximo de vecinos + suavizado) para no encoger curvas hacia adentro
        val outer = FloatArray(rayCount) { i ->
            val prev = radii[(i - 1 + rayCount) % rayCount]
            val curr = radii[i]
            val next = radii[(i + 1) % rayCount]
            max(curr, (prev + next) * 0.5f)
        }
        val smooth = FloatArray(rayCount) { i ->
            (outer[(i - 1 + rayCount) % rayCount] + 2f * outer[i] + outer[(i + 1) % rayCount]) / 4f
        }

        return (0 until rayCount).map { i ->
            val angle = 2.0 * PI * i / rayCount
            val sxp = cx + cos(angle).toFloat() * smooth[i]
            val syp = cy + sin(angle).toFloat() * smooth[i]
            RawPoint(
                x = ((left + sxp / k) / bw).coerceIn(0f, 1f),
                y = ((top + syp / k) / bh).coerceIn(0f, 1f)
            )
        }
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
