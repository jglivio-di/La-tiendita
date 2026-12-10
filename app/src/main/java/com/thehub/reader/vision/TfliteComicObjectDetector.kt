package com.thehub.reader.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Detector de viñetas y globos con un modelo .tflite estilo Ultralytics YOLOv8 / YOLO11
 * exportado SIN NMS integrada (soporta entrada NHWC [1, H, W, 3] y NCHW [1, 3, H, W]).
 *
 * Contrato esperado (se valida al construir y falla con un mensaje claro si no coincide):
 *  - Entrada  : [1, H, W, 3] (NHWC) o [1, 3, H, W] (NCHW), FLOAT32 (RGB 0..1) o UINT8 (RGB 0..255).
 *               Letterbox gris 114.
 *  - Salida   : UN tensor FLOAT32 de rango 3: [1, 4 + C, N] (channels-first) o [1, N, 4 + C].
 *  - Por caja : cx, cy, w, h, score_clase_0 .. score_clase_{C-1}  (sin objectness).
 *               Las coordenadas pueden venir normalizadas (0..1) o en píxeles de entrada.
 *  - labels   : en el orden de clases del modelo. Por defecto 0 = panel, 1 = bubble.
 *               Si el modelo tiene más clases (texto, onomatopeya...) pasá la lista completa;
 *               LocalPageVisionAnalyzer solo usa "panel" y "bubble" e ignora el resto.
 *
 * NO cubre (a propósito, para no adivinar): SSD con TFLite_Detection_PostProcess (4 tensores de
 * salida) ni YOLOv5 (con objectness). Si el modelo es de esos tipos, el constructor lo dice.
 *
 * El Interpreter no es thread-safe: las llamadas se serializan con un Mutex.
 * Llamar a [close] al terminar (p. ej. en ViewModel.onCleared) para liberar el modelo.
 */
class TfliteComicObjectDetector(
    model: MappedByteBuffer,
    private val labels: List<String> = listOf("panel", "bubble"),
    numThreads: Int = 4,
    private val scoreThreshold: Float = 0.25f,
    private val iouThreshold: Float = 0.50f,
    private val maxDetections: Int = 100,
    /** Descarta recuadros casi contenidos en otro de la misma clase (duplicados anidados). */
    private val containmentThreshold: Float = 0.85f
) : ComicObjectDetector, Closeable {

    private class ModelInfo(
        val inputW: Int,
        val inputH: Int,
        val inputType: DataType,
        val inputChannelsFirst: Boolean,
        val channelsFirst: Boolean,
        val numClasses: Int,
        val numCandidates: Int,
        val outDim1: Int,
        val outDim2: Int,
        val endToEnd: Boolean
    )

    private val interpreter: Interpreter
    private val inputW: Int
    private val inputH: Int
    private val inputType: DataType
    private val inputChannelsFirst: Boolean
    private val channelsFirst: Boolean
    private val numClasses: Int
    private val numCandidates: Int
    private val outDim1: Int
    private val outDim2: Int
    /** YOLO26 / YOLOv10 exportado sin NMS: filas [x1, y1, x2, y2, score, clase] ya filtradas por el modelo. */
    private val endToEnd: Boolean
    private val inputBuffer: ByteBuffer
    private val mutex = Mutex()

    init {
        val options = Interpreter.Options().apply { setNumThreads(numThreads) }
        val itp = Interpreter(model, options)
        val info = try {
            inspect(itp, labels)
        } catch (t: Throwable) {
            itp.close()
            throw t
        }
        interpreter = itp
        inputW = info.inputW
        inputH = info.inputH
        inputType = info.inputType
        inputChannelsFirst = info.inputChannelsFirst
        channelsFirst = info.channelsFirst
        numClasses = info.numClasses
        numCandidates = info.numCandidates
        outDim1 = info.outDim1
        outDim2 = info.outDim2
        endToEnd = info.endToEnd

        val bytesPerChannel = if (inputType == DataType.FLOAT32) 4 else 1
        inputBuffer = ByteBuffer
            .allocateDirect(inputW * inputH * 3 * bytesPerChannel)
            .order(ByteOrder.nativeOrder())
    }

    // Buffers reutilizables: las llamadas están serializadas por el Mutex, así que no hace falta
    // reservar ~10 MB por página (pixeles, bitmap del letterbox, salida del modelo).
    private val pixels = IntArray(inputW * inputH)
    private val floatInput = FloatArray(if (inputType == DataType.FLOAT32) inputW * inputH * 3 else 0)
    private val byteInput = ByteArray(if (inputType == DataType.UINT8) inputW * inputH * 3 else 0)
    private val output = Array(1) { Array(outDim1) { FloatArray(outDim2) } }
    private val letterboxBitmap: Bitmap = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
    private val letterboxCanvas = Canvas(letterboxBitmap)
    private val letterboxDstRect = RectF()
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    // Cierre seguro: close() marca el detector como cerrado y libera el modelo en cuanto
    // termine la inferencia en curso (si la hay). Nunca se libera con una inferencia activa.
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Se decide en la primera detección: los modelos no mezclan 0..1 con píxeles. */
    @Volatile private var coordsNormalized: Boolean? = null

    /** Valida el contrato del modelo y falla con un mensaje claro si no coincide. */
    private fun inspect(itp: Interpreter, labels: List<String>): ModelInfo {
        val inTensor = itp.getInputTensor(0)
        val inShape = inTensor.shape()
        val outTensor = itp.getOutputTensor(0)
        val outShape = outTensor.shape()
        // Mandá estas líneas (logcat, tag TfliteDetector) si necesitás que ajuste el decode.
        Log.i(TAG, "modelo: entrada=${inShape.toList()} ${inTensor.dataType()} " +
            "salidas=${itp.outputTensorCount} salida0=${outShape.toList()} ${outTensor.dataType()}")

        require(itp.outputTensorCount == 1) {
            "El modelo tiene ${itp.outputTensorCount} tensores de salida: parece un SSD con " +
                "postproceso integrado. Este detector es solo para YOLOv8/11 (1 salida)."
        }
        require(inShape.size == 4 && inShape[0] == 1) {
            "Entrada no soportada ${inShape.toList()}: se espera [1, H, W, 3] o [1, 3, H, W]."
        }
        val isNhwc = inShape[3] == 3
        val isNchw = inShape[1] == 3 && !isNhwc
        require(isNhwc || isNchw) {
            "Entrada no soportada ${inShape.toList()}: el canal RGB (3) debe estar en eje 3 (NHWC) o eje 1 (NCHW)."
        }
        val type = inTensor.dataType()
        require(type == DataType.FLOAT32 || type == DataType.UINT8) {
            "Tipo de entrada no soportado: $type (FLOAT32 o UINT8)."
        }
        require(outTensor.dataType() == DataType.FLOAT32) {
            "Salida ${outTensor.dataType()} no soportada: exportá en float32."
        }
        require(outShape.size == 3 && outShape[0] == 1) {
            "Salida no soportada ${outShape.toList()}: se espera [1, 4+C, N] o [1, N, 4+C]."
        }

        val d1 = outShape[1]
        val d2 = outShape[2]
        val h0 = if (isNhwc) inShape[1] else inShape[2]
        val w0 = if (isNhwc) inShape[2] else inShape[3]
        // End-to-end (YOLO26 / YOLOv10): [1, maxDet, 6] con maxDet <= 1000. Los exports clásicos
        // tienen N >= 2100 candidatos, así que no se confunden.
        if (d2 == 6 && d1 in 7..1000) {
            Log.i(TAG, "salida end-to-end detectada [1,$d1,6]: se decodifica como xyxy+score+clase")
            return ModelInfo(
                inputW = w0, inputH = h0, inputType = type,
                inputChannelsFirst = isNchw, channelsFirst = false,
                numClasses = labels.size, numCandidates = d1,
                outDim1 = d1, outDim2 = d2, endToEnd = true
            )
        }
        val expectedChannels = 4 + labels.size
        val chFirst = when {
            d1 == expectedChannels && d2 != expectedChannels -> true
            d2 == expectedChannels && d1 != expectedChannels -> false
            else -> d1 < d2
        }
        val channels = if (chFirst) d1 else d2
        val classes = channels - 4
        check(classes >= 1) { "La salida ${outShape.toList()} no tiene canales de clase." }
        check(classes == labels.size) {
            "El modelo tiene $classes clases pero labels tiene ${labels.size} ($labels). " +
                "Pasá las etiquetas en el orden del modelo."
        }
        val h = if (isNhwc) inShape[1] else inShape[2]
        val w = if (isNhwc) inShape[2] else inShape[3]
        return ModelInfo(
            inputW = w,
            inputH = h,
            inputType = type,
            inputChannelsFirst = isNchw,
            channelsFirst = chFirst,
            numClasses = classes,
            numCandidates = if (chFirst) d2 else d1,
            outDim1 = d1,
            outDim2 = d2,
            endToEnd = false
        )
    }

    override suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection> =
        mutex.withLock {
            if (closed.get()) return@withLock emptyList<RawObjectDetection>()
            val lb = fillInputBuffer(bitmap)
            interpreter.run(inputBuffer, output)
            decode(output[0], lb, bitmap.width, bitmap.height)
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (mutex.tryLock()) {
            try {
                release()
            } finally {
                mutex.unlock()
            }
        } else {
            // Hay una inferencia en curso: se libera apenas suelte el lock.
            cleanupScope.launch { mutex.withLock { release() } }
        }
    }

    private fun release() {
        if (released.compareAndSet(false, true)) {
            interpreter.close()
            letterboxBitmap.recycle()
        }
    }

    // ---------------------------------------------------------------- preprocesado

    private class Letterbox(val scale: Float, val padX: Float, val padY: Float)

    private fun fillInputBuffer(src: Bitmap): Letterbox {
        val scale = min(inputW.toFloat() / src.width, inputH.toFloat() / src.height)
        val newW = max(1, (src.width * scale).roundToInt())
        val newH = max(1, (src.height * scale).roundToInt())
        val padX = (inputW - newW) / 2f
        val padY = (inputH - newH) / 2f

        letterboxDstRect.set(padX, padY, padX + newW, padY + newH)
        letterboxCanvas.drawColor(Color.rgb(114, 114, 114))
        letterboxCanvas.drawBitmap(src, null, letterboxDstRect, letterboxPaint)
        letterboxBitmap.getPixels(pixels, 0, inputW, 0, 0, inputW, inputH)

        // Se arma un array plano y se vuelca al buffer de una vez (en vez de ~1,2 M de put sueltos).
        val n = inputW * inputH
        inputBuffer.rewind()
        if (inputType == DataType.FLOAT32) {
            val f = floatInput
            if (inputChannelsFirst) {
                for (i in 0 until n) {
                    val p = pixels[i]
                    f[i] = ((p shr 16) and 0xFF) * INV_255
                    f[n + i] = ((p shr 8) and 0xFF) * INV_255
                    f[2 * n + i] = (p and 0xFF) * INV_255
                }
            } else {
                var j = 0
                for (i in 0 until n) {
                    val p = pixels[i]
                    f[j++] = ((p shr 16) and 0xFF) * INV_255
                    f[j++] = ((p shr 8) and 0xFF) * INV_255
                    f[j++] = (p and 0xFF) * INV_255
                }
            }
            inputBuffer.asFloatBuffer().put(f)
        } else {
            val b = byteInput
            if (inputChannelsFirst) {
                for (i in 0 until n) {
                    val p = pixels[i]
                    b[i] = ((p shr 16) and 0xFF).toByte()
                    b[n + i] = ((p shr 8) and 0xFF).toByte()
                    b[2 * n + i] = (p and 0xFF).toByte()
                }
            } else {
                var j = 0
                for (i in 0 until n) {
                    val p = pixels[i]
                    b[j++] = ((p shr 16) and 0xFF).toByte()
                    b[j++] = ((p shr 8) and 0xFF).toByte()
                    b[j++] = (p and 0xFF).toByte()
                }
            }
            inputBuffer.put(b)
        }
        inputBuffer.rewind()
        return Letterbox(scale, padX, padY)
    }

    // ---------------------------------------------------------------- decodificación + NMS

    private class Candidate(
        val cx: Float, val cy: Float, val w: Float, val h: Float,
        val classId: Int, val score: Float
    )

    private class Scored(val classId: Int, val score: Float, val box: Rect)

    private fun decode(
        raw: Array<FloatArray>,
        lb: Letterbox,
        srcW: Int,
        srcH: Int
    ): List<RawObjectDetection> {
        if (endToEnd) return decodeEndToEnd(raw, lb, srcW, srcH)

        fun value(channel: Int, i: Int): Float =
            if (channelsFirst) raw[channel][i] else raw[i][channel]

        val candidates = ArrayList<Candidate>()
        for (i in 0 until numCandidates) {
            var bestClass = -1
            var bestScore = 0f
            for (c in 0 until numClasses) {
                val s = value(4 + c, i)
                if (s > bestScore) {
                    bestScore = s
                    bestClass = c
                }
            }
            if (bestClass >= 0 && bestScore >= scoreThreshold) {
                candidates.add(
                    Candidate(value(0, i), value(1, i), value(2, i), value(3, i), bestClass, bestScore)
                )
            }
        }
        if (candidates.isEmpty()) return emptyList()

        // Algunos exports devuelven 0..1 y otros píxeles de entrada: se detecta por magnitud.
        val normalized = coordsNormalized
            ?: candidates.all { max(max(it.cx, it.cy), max(it.w, it.h)) <= 1.5f }
                .also { coordsNormalized = it }
        val sx = if (normalized) inputW.toFloat() else 1f
        val sy = if (normalized) inputH.toFloat() else 1f

        val scored = candidates.mapNotNull { c ->
            val cxPx = c.cx * sx
            val cyPx = c.cy * sy
            val wPx = c.w * sx
            val hPx = c.h * sy
            // Del espacio letterbox (entrada del modelo) a coordenadas normalizadas de la página.
            val left = ((cxPx - wPx / 2f - lb.padX) / lb.scale / srcW).coerceIn(0f, 1f)
            val right = ((cxPx + wPx / 2f - lb.padX) / lb.scale / srcW).coerceIn(0f, 1f)
            val top = ((cyPx - hPx / 2f - lb.padY) / lb.scale / srcH).coerceIn(0f, 1f)
            val bottom = ((cyPx + hPx / 2f - lb.padY) / lb.scale / srcH).coerceIn(0f, 1f)
            if (right - left <= 0.005f || bottom - top <= 0.005f) null
            else Scored(c.classId, c.score, Rect(left, top, right, bottom))
        }

        return nms(scored).map { d ->
            RawObjectDetection(
                label = labels[d.classId],
                confidence = d.score,
                normalizedBox = d.box
            )
        }
    }

    private var e2eLogged = false

    private fun decodeEndToEnd(
        raw: Array<FloatArray>,
        lb: Letterbox,
        srcW: Int,
        srcH: Int
    ): List<RawObjectDetection> {
        var maxCoord = 0f
        val rows = ArrayList<FloatArray>()
        for (i in 0 until numCandidates) {
            val r = raw[i]
            if (r.size >= 6 && r[4] >= scoreThreshold) {
                rows.add(r)
                maxCoord = max(maxCoord, max(max(r[0], r[1]), max(r[2], r[3])))
            }
        }
        if (rows.isEmpty()) return emptyList()
        if (!e2eLogged) {
            e2eLogged = true
            val hist = rows.groupingBy { it[5].roundToInt() }.eachCount()
            // Si "panel" y "text" salen invertidos, se ve acá (tag TfliteDetector).
            Log.i(TAG, "end-to-end: histograma de clases (id=cantidad) $hist, coordenadas ${if (maxCoord <= 1.5f) "normalizadas" else "en píxeles"}")
        }
        val normalized = maxCoord <= 1.5f
        val sx = if (normalized) inputW.toFloat() else 1f
        val sy = if (normalized) inputH.toFloat() else 1f
        val scored = rows.mapNotNull { r ->
            val classId = r[5].roundToInt().coerceIn(0, labels.size - 1)
            val x1 = min(r[0], r[2]) * sx
            val x2 = max(r[0], r[2]) * sx
            val y1 = min(r[1], r[3]) * sy
            val y2 = max(r[1], r[3]) * sy
            val left = ((x1 - lb.padX) / lb.scale / srcW).coerceIn(0f, 1f)
            val right = ((x2 - lb.padX) / lb.scale / srcW).coerceIn(0f, 1f)
            val top = ((y1 - lb.padY) / lb.scale / srcH).coerceIn(0f, 1f)
            val bottom = ((y2 - lb.padY) / lb.scale / srcH).coerceIn(0f, 1f)
            if (right - left <= 0.005f || bottom - top <= 0.005f) null
            else Scored(classId, r[4], Rect(left, top, right, bottom))
        }
        return nms(scored).map { d ->
            RawObjectDetection(label = labels[d.classId], confidence = d.score, normalizedBox = d.box)
        }
    }

    /** NMS por clase: un globo no suprime a una viñeta que lo contiene. */
    private fun nms(input: List<Scored>): List<Scored> {
        val kept = ArrayList<Scored>()
        for (cand in input.sortedByDescending { it.score }) {
            val suppressed = kept.any {
                it.classId == cand.classId && (iou(it.box, cand.box) > iouThreshold || nested(it.box, cand.box))
            }
            if (!suppressed) kept.add(cand)
            if (kept.size >= maxDetections) break
        }
        return kept
    }

    /**
     * Duplicado anidado: uno casi dentro del otro y de tamaño comparable. La condición de tamaño
     * evita borrar una viñeta chica legítima dentro de una grande (viñeta insertada).
     */
    private fun nested(a: Rect, b: Rect): Boolean {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val areaA = a.width * a.height
        val areaB = b.width * b.height
        val small = min(areaA, areaB)
        val large = max(areaA, areaB)
        if (small <= 0f || large <= 0f) return false
        return inter / small > containmentThreshold && small / large > 0.35f
    }

    private fun iou(a: Rect, b: Rect): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 0f) 0f else inter / union
    }

    companion object {
        private const val TAG = "TfliteDetector"
        private const val INV_255 = 1f / 255f

        /**
         * Carga el modelo desde app/src/main/assets. Requiere que el .tflite NO se comprima
         * (ver androidResources.noCompress en app/build.gradle.kts), si no openFd() falla.
         */
        fun fromAsset(
            context: Context,
            assetName: String,
            labels: List<String> = listOf("panel", "bubble"),
            numThreads: Int = 4
        ): TfliteComicObjectDetector {
            val mapped: MappedByteBuffer = context.assets.openFd(assetName).use { fd ->
                FileInputStream(fd.fileDescriptor).use { input ->
                    input.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            return TfliteComicObjectDetector(mapped, labels, numThreads)
        }
    }
}
