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
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Detector especializado para modelos YOLOv4 / YOLOv4-tiny exportados a TensorFlow Lite
 * (`yolo_seeneva.tflite` entrenado sobre Seeneva / Manga109 para globos de texto).
 *
 * Soporta automáticamente las variantes habituales de exportación YOLOv4 TFLite:
 *  1. Salida única `[1, N, 4 + C]` / `[1, N, 5 + C]` o transpuesta `[1, 4 + C, N]` / `[1, 5 + C, N]`.
 *  2. Dos tensores de salida: `boxes` `[1, N, 1, 4]` o `[1, N, 4]` y `scores` `[1, N, C]`.
 *  3. Cuatro tensores estilo TFLite Detection PostProcess (`boxes`, `classes`, `scores`, `count`).
 */
class YoloV4BubbleDetector(
    model: MappedByteBuffer,
    private val labels: List<String> = listOf("bubble"),
    numThreads: Int = 4,
    private val scoreThreshold: Float = 0.28f,
    private val iouThreshold: Float = 0.48f,
    private val maxDetections: Int = 120,
    private val containmentThreshold: Float = 0.84f,
    private val boxFormat: BoxEncoding = BoxEncoding.AUTO
) : ComicObjectDetector, Closeable {

    enum class BoxEncoding {
        AUTO,
        CENTER_XYWH,
        CORNER_YXYX,
        CORNER_XYXY
    }

    private sealed interface OutputLayout {
        data class SingleTensor(
            val outDim1: Int,
            val outDim2: Int,
            val numBoxes: Int,
            val stride: Int,
            val channelsFirst: Boolean,
            val hasObjectness: Boolean
        ) : OutputLayout

        data class DualTensor(
            val boxesTensorIndex: Int,
            val scoresTensorIndex: Int,
            val numBoxes: Int,
            val numClasses: Int,
            val boxesRank4: Boolean
        ) : OutputLayout

        data class PostProcessedFourTensor(
            val maxDetectionsOut: Int
        ) : OutputLayout
    }

    private val interpreter: Interpreter
    private val inputW: Int
    private val inputH: Int
    private val inputType: DataType
    private val inputChannelsFirst: Boolean
    private val outputLayout: OutputLayout
    private val inputBuffer: ByteBuffer
    private val mutex = Mutex()

    // Buffers preasignados para cero presión de GC entre páginas
    private val pixels: IntArray
    private val floatInput: FloatArray
    private val byteInput: ByteArray
    private val letterboxBitmap: Bitmap
    private val letterboxCanvas: Canvas
    private val letterboxDstRect = RectF()
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    // Buffers de salida reutilizables según layout
    private var singleOutBuffer: Array<Array<FloatArray>>? = null
    private var dualBoxesRank3: Array<Array<FloatArray>>? = null
    private var dualBoxesRank4: Array<Array<Array<FloatArray>>>? = null
    private var dualScoresBuffer: Array<Array<FloatArray>>? = null
    private var postBoxesBuffer: Array<Array<FloatArray>>? = null
    private var postClassesBuffer: Array<FloatArray>? = null
    private var postScoresBuffer: Array<FloatArray>? = null
    private var postCountBuffer: FloatArray? = null

    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var coordsNormalized: Boolean? = null
    @Volatile private var resolvedEncoding: BoxEncoding? =
        if (boxFormat == BoxEncoding.AUTO) null else boxFormat

    init {
        val options = Interpreter.Options().apply { setNumThreads(numThreads) }
        val itp = Interpreter(model, options)
        try {
            val inTensor = itp.getInputTensor(0)
            val inShape = inTensor.shape()
            require(inShape.size == 4 && inShape[0] == 1) {
                "YOLOv4: entrada no soportada ${inShape.toList()}, se esperaba [1, H, W, 3] o [1, 3, H, W]."
            }
            val isNhwc = inShape[3] == 3
            val isNchw = inShape[1] == 3 && !isNhwc
            require(isNhwc || isNchw) {
                "YOLOv4: canales RGB no encontrados en ${inShape.toList()}."
            }
            inputType = inTensor.dataType()
            require(inputType == DataType.FLOAT32 || inputType == DataType.UINT8) {
                "YOLOv4: tipo de entrada no soportado ($inputType)."
            }
            inputChannelsFirst = isNchw
            inputH = if (isNhwc) inShape[1] else inShape[2]
            inputW = if (isNhwc) inShape[2] else inShape[3]

            outputLayout = inspectOutputs(itp, labels)
            allocateOutputBuffers(outputLayout)

            val bytesPerChannel = if (inputType == DataType.FLOAT32) 4 else 1
            inputBuffer = ByteBuffer
                .allocateDirect(inputW * inputH * 3 * bytesPerChannel)
                .order(ByteOrder.nativeOrder())

            pixels = IntArray(inputW * inputH)
            floatInput = FloatArray(if (inputType == DataType.FLOAT32) inputW * inputH * 3 else 0)
            byteInput = ByteArray(if (inputType == DataType.UINT8) inputW * inputH * 3 else 0)
            letterboxBitmap = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
            letterboxCanvas = Canvas(letterboxBitmap)
            interpreter = itp

            Log.i(
                TAG,
                "YOLOv4 cargado: input=${inShape.toList()} ($inputType), layout=$outputLayout, labels=$labels"
            )
        } catch (t: Throwable) {
            itp.close()
            throw t
        }
    }

    private fun inspectOutputs(itp: Interpreter, labels: List<String>): OutputLayout {
        val count = itp.outputTensorCount
        for (idx in 0 until count) {
            val t = itp.getOutputTensor(idx)
            Log.i(TAG, "YOLOv4 salida[$idx]: shape=${t.shape().toList()} type=${t.dataType()}")
        }

        return when (count) {
            1 -> {
                val shape = itp.getOutputTensor(0).shape()
                require(shape.size == 3 && shape[0] == 1) {
                    "YOLOv4 salida única no soportada: ${shape.toList()}"
                }
                val d1 = shape[1]
                val d2 = shape[2]
                val c = labels.size
                val chFirst = when {
                    (d1 == 4 + c || d1 == 5 + c) && (d2 != 4 + c && d2 != 5 + c) -> true
                    (d2 == 4 + c || d2 == 5 + c) && (d1 != 4 + c && d1 != 5 + c) -> false
                    else -> d1 < d2
                }
                val stride = if (chFirst) d1 else d2
                val numBoxes = if (chFirst) d2 else d1
                val hasObj = when (stride) {
                    4 + c -> false
                    5 + c -> true
                    else -> stride > 5
                }
                OutputLayout.SingleTensor(
                    outDim1 = d1,
                    outDim2 = d2,
                    numBoxes = numBoxes,
                    stride = stride,
                    channelsFirst = chFirst,
                    hasObjectness = hasObj
                )
            }

            2 -> {
                val s0 = itp.getOutputTensor(0).shape()
                val s1 = itp.getOutputTensor(1).shape()
                val is0Boxes = (s0.size == 4 && s0[3] == 4) ||
                    (s0.size == 3 && s0[2] == 4 && s1.size == 3 && s1[2] != 4)
                val boxesIdx = if (is0Boxes) 0 else 1
                val scoresIdx = 1 - boxesIdx
                val bShape = itp.getOutputTensor(boxesIdx).shape()
                val scShape = itp.getOutputTensor(scoresIdx).shape()
                require(scShape.size == 3 && scShape[0] == 1) {
                    "YOLOv4 tensor de scores inválido: ${scShape.toList()}"
                }
                OutputLayout.DualTensor(
                    boxesTensorIndex = boxesIdx,
                    scoresTensorIndex = scoresIdx,
                    numBoxes = scShape[1],
                    numClasses = scShape[2],
                    boxesRank4 = bShape.size == 4
                )
            }

            4 -> {
                val bShape = itp.getOutputTensor(0).shape()
                require(bShape.size == 3 && bShape[0] == 1 && bShape[2] == 4) {
                    "YOLOv4 PostProcess salida[0] inválida: ${bShape.toList()}"
                }
                OutputLayout.PostProcessedFourTensor(maxDetectionsOut = bShape[1])
            }

            else -> error("YOLOv4: cantidad de tensores de salida no soportada ($count).")
        }
    }

    private fun allocateOutputBuffers(layout: OutputLayout) {
        when (layout) {
            is OutputLayout.SingleTensor -> {
                singleOutBuffer = Array(1) { Array(layout.outDim1) { FloatArray(layout.outDim2) } }
            }
            is OutputLayout.DualTensor -> {
                if (layout.boxesRank4) {
                    dualBoxesRank4 = Array(1) { Array(layout.numBoxes) { Array(1) { FloatArray(4) } } }
                } else {
                    dualBoxesRank3 = Array(1) { Array(layout.numBoxes) { FloatArray(4) } }
                }
                dualScoresBuffer = Array(1) { Array(layout.numBoxes) { FloatArray(layout.numClasses) } }
            }
            is OutputLayout.PostProcessedFourTensor -> {
                val n = layout.maxDetectionsOut
                postBoxesBuffer = Array(1) { Array(n) { FloatArray(4) } }
                postClassesBuffer = Array(1) { FloatArray(n) }
                postScoresBuffer = Array(1) { FloatArray(n) }
                postCountBuffer = FloatArray(1)
            }
        }
    }

    override suspend fun detectObjects(bitmap: Bitmap): List<RawObjectDetection> =
        mutex.withLock {
            if (closed.get()) return@withLock emptyList()
            val lb = fillInputBuffer(bitmap)
            return@withLock when (val layout = outputLayout) {
                is OutputLayout.SingleTensor -> {
                    val out = singleOutBuffer!!
                    interpreter.run(inputBuffer, out)
                    decodeSingleTensor(out[0], layout, lb, bitmap.width, bitmap.height)
                }
                is OutputLayout.DualTensor -> {
                    val boxesObj: Any = if (layout.boxesRank4) dualBoxesRank4!! else dualBoxesRank3!!
                    val scores = dualScoresBuffer!!
                    val outputs = mutableMapOf<Int, Any>(
                        layout.boxesTensorIndex to boxesObj,
                        layout.scoresTensorIndex to scores
                    )
                    interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)
                    decodeDualTensor(layout, lb, bitmap.width, bitmap.height)
                }
                is OutputLayout.PostProcessedFourTensor -> {
                    val boxes = postBoxesBuffer!!
                    val classes = postClassesBuffer!!
                    val scores = postScoresBuffer!!
                    val count = postCountBuffer!!
                    val outputs = mutableMapOf<Int, Any>(
                        0 to boxes,
                        1 to classes,
                        2 to scores,
                        3 to count
                    )
                    interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)
                    decodePostProcessed(
                        boxes[0], classes[0], scores[0], count[0].roundToInt(),
                        layout.maxDetectionsOut, lb, bitmap.width, bitmap.height
                    )
                }
            }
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
            cleanupScope.launch { mutex.withLock { release() } }
        }
    }

    private fun release() {
        if (released.compareAndSet(false, true)) {
            interpreter.close()
            letterboxBitmap.recycle()
        }
    }

    // ---------------------------------------------------------------- preprocesado letterbox

    private class Letterbox(val scale: Float, val padX: Float, val padY: Float)

    private fun fillInputBuffer(src: Bitmap): Letterbox {
        val scale = min(inputW.toFloat() / src.width, inputH.toFloat() / src.height)
        val newW = max(1, (src.width * scale).roundToInt())
        val newH = max(1, (src.height * scale).roundToInt())
        val padX = (inputW - newW) / 2f
        val padY = (inputH - newH) / 2f

        letterboxDstRect.set(padX, padY, padX + newW, padY + newH)
        // Darknet YOLOv4 usa relleno neutro 128; dibujamos directo sin bitmap intermedio.
        letterboxCanvas.drawColor(Color.rgb(128, 128, 128))
        letterboxCanvas.drawBitmap(src, null, letterboxDstRect, letterboxPaint)
        letterboxBitmap.getPixels(pixels, 0, inputW, 0, 0, inputW, inputH)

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

    // ---------------------------------------------------------------- decodificación

    private class RawCandidate(
        val v0: Float,
        val v1: Float,
        val v2: Float,
        val v3: Float,
        val classId: Int,
        val score: Float
    )

    private class Scored(val classId: Int, val score: Float, val box: Rect)

    private fun normalizeProbability(raw: Float): Float =
        if (raw < 0f || raw > 1.001f) {
            1f / (1f + exp(-raw.coerceIn(-20f, 20f)))
        } else {
            raw
        }

    private fun decodeSingleTensor(
        raw: Array<FloatArray>,
        layout: OutputLayout.SingleTensor,
        lb: Letterbox,
        srcW: Int,
        srcH: Int
    ): List<RawObjectDetection> {
        val scoreStart = if (layout.hasObjectness) 5 else 4
        val usableClasses = min(labels.size, layout.stride - scoreStart)
        if (usableClasses <= 0) return emptyList()

        fun value(channel: Int, i: Int): Float =
            if (layout.channelsFirst) raw[channel][i] else raw[i][channel]

        val candidates = ArrayList<RawCandidate>()
        for (i in 0 until layout.numBoxes) {
            val obj = if (layout.hasObjectness) normalizeProbability(value(4, i)) else 1f
            if (layout.hasObjectness && obj < scoreThreshold * 0.5f) continue

            var bestClass = -1
            var bestScore = 0f
            for (c in 0 until usableClasses) {
                val s = normalizeProbability(value(scoreStart + c, i)) * obj
                if (s > bestScore) {
                    bestScore = s
                    bestClass = c
                }
            }
            if (bestClass >= 0 && bestScore >= scoreThreshold) {
                candidates.add(
                    RawCandidate(value(0, i), value(1, i), value(2, i), value(3, i), bestClass, bestScore)
                )
            }
        }
        return projectAndNms(candidates, lb, srcW, srcH, defaultCornerYxyx = false)
    }

    private fun decodeDualTensor(
        layout: OutputLayout.DualTensor,
        lb: Letterbox,
        srcW: Int,
        srcH: Int
    ): List<RawObjectDetection> {
        val scores = dualScoresBuffer!![0]
        val usableClasses = min(labels.size, layout.numClasses)
        val candidates = ArrayList<RawCandidate>()

        for (i in 0 until layout.numBoxes) {
            val scRow = scores[i]
            var bestClass = -1
            var bestScore = 0f
            for (c in 0 until usableClasses) {
                val s = normalizeProbability(scRow[c])
                if (s > bestScore) {
                    bestScore = s
                    bestClass = c
                }
            }
            if (bestClass >= 0 && bestScore >= scoreThreshold) {
                val b = if (layout.boxesRank4) dualBoxesRank4!![0][i][0] else dualBoxesRank3!![0][i]
                candidates.add(RawCandidate(b[0], b[1], b[2], b[3], bestClass, bestScore))
            }
        }
        return projectAndNms(candidates, lb, srcW, srcH, defaultCornerYxyx = true)
    }

    private fun decodePostProcessed(
        boxes: Array<FloatArray>,
        classes: FloatArray,
        scores: FloatArray,
        count: Int,
        maxOut: Int,
        lb: Letterbox,
        srcW: Int,
        srcH: Int
    ): List<RawObjectDetection> {
        val limit = count.coerceIn(0, maxOut)
        val candidates = ArrayList<RawCandidate>(limit)
        for (i in 0 until limit) {
            val s = normalizeProbability(scores[i])
            val cid = classes[i].roundToInt()
            if (s >= scoreThreshold && cid in labels.indices) {
                val b = boxes[i]
                candidates.add(RawCandidate(b[0], b[1], b[2], b[3], cid, s))
            }
        }
        return projectAndNms(candidates, lb, srcW, srcH, defaultCornerYxyx = true)
    }

    private fun projectAndNms(
        candidates: List<RawCandidate>,
        lb: Letterbox,
        srcW: Int,
        srcH: Int,
        defaultCornerYxyx: Boolean
    ): List<RawObjectDetection> {
        if (candidates.isEmpty()) return emptyList()

        val normalized = coordsNormalized
            ?: candidates.all { max(max(it.v0, it.v1), max(it.v2, it.v3)) <= 1.5f }
                .also { coordsNormalized = it }

        val encoding = resolvedEncoding ?: inferEncoding(candidates, defaultCornerYxyx).also {
            resolvedEncoding = it
        }

        val sx = if (normalized) inputW.toFloat() else 1f
        val sy = if (normalized) inputH.toFloat() else 1f

        val scored = candidates.mapNotNull { c ->
            val x1Px: Float
            val y1Px: Float
            val x2Px: Float
            val y2Px: Float

            when (encoding) {
                BoxEncoding.CENTER_XYWH, BoxEncoding.AUTO -> {
                    val cx = c.v0 * sx
                    val cy = c.v1 * sy
                    val w = c.v2 * sx
                    val h = c.v3 * sy
                    x1Px = cx - w / 2f
                    y1Px = cy - h / 2f
                    x2Px = cx + w / 2f
                    y2Px = cy + h / 2f
                }
                BoxEncoding.CORNER_YXYX -> {
                    y1Px = c.v0 * sy
                    x1Px = c.v1 * sx
                    y2Px = c.v2 * sy
                    x2Px = c.v3 * sx
                }
                BoxEncoding.CORNER_XYXY -> {
                    x1Px = c.v0 * sx
                    y1Px = c.v1 * sy
                    x2Px = c.v2 * sx
                    y2Px = c.v3 * sy
                }
            }

            val left = ((x1Px - lb.padX) / lb.scale / srcW).coerceIn(0f, 1f)
            val right = ((x2Px - lb.padX) / lb.scale / srcW).coerceIn(0f, 1f)
            val top = ((y1Px - lb.padY) / lb.scale / srcH).coerceIn(0f, 1f)
            val bottom = ((y2Px - lb.padY) / lb.scale / srcH).coerceIn(0f, 1f)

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

    private fun inferEncoding(
        candidates: List<RawCandidate>,
        defaultCornerYxyx: Boolean
    ): BoxEncoding {
        val cornerLikeRatio = candidates.count { it.v2 > it.v0 && it.v3 > it.v1 }.toFloat() / candidates.size
        return when {
            defaultCornerYxyx && cornerLikeRatio >= 0.75f -> BoxEncoding.CORNER_YXYX
            !defaultCornerYxyx && cornerLikeRatio >= 0.92f -> BoxEncoding.CORNER_XYXY
            else -> BoxEncoding.CENTER_XYWH
        }
    }

    private fun nms(input: List<Scored>): List<Scored> {
        val kept = ArrayList<Scored>()
        for (cand in input.sortedByDescending { it.score }) {
            val suppressed = kept.any {
                it.classId == cand.classId &&
                    (iou(it.box, cand.box) > iouThreshold || nested(it.box, cand.box))
            }
            if (!suppressed) kept.add(cand)
            if (kept.size >= maxDetections) break
        }
        return kept
    }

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
        private const val TAG = "YoloV4BubbleDetector"
        private const val INV_255 = 1f / 255f

        fun fromAsset(
            context: Context,
            assetName: String,
            labels: List<String> = listOf("bubble"),
            numThreads: Int = 4,
            scoreThreshold: Float = 0.28f,
            boxFormat: BoxEncoding = BoxEncoding.AUTO
        ): YoloV4BubbleDetector {
            val mapped: MappedByteBuffer = context.assets.openFd(assetName).use { fd ->
                FileInputStream(fd.fileDescriptor).use { input ->
                    input.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            return YoloV4BubbleDetector(
                model = mapped,
                labels = labels,
                numThreads = numThreads,
                scoreThreshold = scoreThreshold,
                boxFormat = boxFormat
            )
        }
    }
}
