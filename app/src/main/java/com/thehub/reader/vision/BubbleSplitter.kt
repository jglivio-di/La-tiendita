package com.thehub.reader.vision

import androidx.compose.ui.geometry.Rect
import com.thehub.reader.model.DetectedBubble
import com.thehub.reader.model.RawPoint
import kotlin.math.abs

object BubbleSplitter {

    fun splitIfMerged(
        bubble: DetectedBubble,
        minSubWidthRatio: Float = 0.25f,
        minSubHeightRatio: Float = 0.25f,
        narrowRatioThreshold: Float = 0.38f
    ): List<DetectedBubble> {
        val rect = bubble.bounds
        if (rect.width <= 0f || rect.height <= 0f) return listOf(bubble)

        if (rect.width >= rect.height * 0.85f) {
            val verticalCut = findBestVerticalSplit(bubble, minSubWidthRatio, narrowRatioThreshold)
            if (verticalCut != null) {
                return createSplitBubbles(bubble, verticalCut.first, horizontal = false)
            }
        }

        if (rect.height >= rect.width * 0.65f) {
            val horizontalCut = findBestHorizontalSplit(bubble, minSubHeightRatio, narrowRatioThreshold)
            if (horizontalCut != null) {
                return createSplitBubbles(bubble, horizontalCut.first, horizontal = true)
            }
        }

        return listOf(bubble)
    }

    private fun findBestVerticalSplit(
        bubble: DetectedBubble,
        minWidthRatio: Float,
        narrowThreshold: Float
    ): Pair<Float, Float>? {
        val rect = bubble.bounds
        val samples = 48
        val heights = FloatArray(samples) { i ->
            val t = (i + 0.5f) / samples
            val x = rect.left + rect.width * t
            measureVerticalSpanAtX(bubble.polygon, rect, x)
        }

        val maxSpan = heights.maxOrNull() ?: return null
        if (maxSpan <= 0f) return null

        val minIdx = (samples * minWidthRatio).toInt().coerceAtLeast(2)
        val maxIdx = (samples * (1f - minWidthRatio)).toInt().coerceAtMost(samples - 3)
        if (minIdx >= maxIdx) return null

        var bestIdx = -1
        var lowestSpan = Float.MAX_VALUE
        for (i in minIdx..maxIdx) {
            if (heights[i] < lowestSpan) {
                lowestSpan = heights[i]
                bestIdx = i
            }
        }

        if (bestIdx != -1 && lowestSpan <= maxSpan * narrowThreshold) {
            var leftPeak = 0f
            for (i in 0 until bestIdx) if (heights[i] > leftPeak) leftPeak = heights[i]
            var rightPeak = 0f
            for (i in bestIdx + 1 until samples) if (heights[i] > rightPeak) rightPeak = heights[i]
            if (leftPeak >= lowestSpan * 2.0f && rightPeak >= lowestSpan * 2.0f) {
                val cutX = rect.left + rect.width * ((bestIdx + 0.5f) / samples)
                return cutX to lowestSpan
            }
        }
        return null
    }

    private fun findBestHorizontalSplit(
        bubble: DetectedBubble,
        minHeightRatio: Float,
        narrowThreshold: Float
    ): Pair<Float, Float>? {
        val rect = bubble.bounds
        val samples = 48
        val widths = FloatArray(samples) { i ->
            val t = (i + 0.5f) / samples
            val y = rect.top + rect.height * t
            measureHorizontalSpanAtY(bubble.polygon, rect, y)
        }

        val maxSpan = widths.maxOrNull() ?: return null
        if (maxSpan <= 0f) return null

        val minIdx = (samples * minHeightRatio).toInt().coerceAtLeast(2)
        val maxIdx = (samples * (1f - minHeightRatio)).toInt().coerceAtMost(samples - 3)
        if (minIdx >= maxIdx) return null

        var bestIdx = -1
        var lowestSpan = Float.MAX_VALUE
        for (i in minIdx..maxIdx) {
            if (widths[i] < lowestSpan) {
                lowestSpan = widths[i]
                bestIdx = i
            }
        }

        if (bestIdx != -1 && lowestSpan <= maxSpan * narrowThreshold) {
            var topPeak = 0f
            for (i in 0 until bestIdx) if (widths[i] > topPeak) topPeak = widths[i]
            var bottomPeak = 0f
            for (i in bestIdx + 1 until samples) if (widths[i] > bottomPeak) bottomPeak = widths[i]
            if (topPeak >= lowestSpan * 2.0f && bottomPeak >= lowestSpan * 2.0f) {
                val cutY = rect.top + rect.height * ((bestIdx + 0.5f) / samples)
                return cutY to lowestSpan
            }
        }
        return null
    }

    private fun measureVerticalSpanAtX(polygon: List<RawPoint>, bounds: Rect, x: Float): Float {
        if (polygon.size < 3) return bounds.height
        val steps = 32
        var insideCount = 0
        for (s in 0 until steps) {
            val y = bounds.top + bounds.height * ((s + 0.5f) / steps)
            if (isPointInPolygon(x, y, polygon)) insideCount++
        }
        return bounds.height * (insideCount.toFloat() / steps)
    }

    private fun measureHorizontalSpanAtY(polygon: List<RawPoint>, bounds: Rect, y: Float): Float {
        if (polygon.size < 3) return bounds.width
        val steps = 32
        var insideCount = 0
        for (s in 0 until steps) {
            val x = bounds.left + bounds.width * ((s + 0.5f) / steps)
            if (isPointInPolygon(x, y, polygon)) insideCount++
        }
        return bounds.width * (insideCount.toFloat() / steps)
    }

    private fun createSplitBubbles(
        original: DetectedBubble,
        cutCoord: Float,
        horizontal: Boolean
    ): List<DetectedBubble> {
        val r = original.bounds
        val (rectA, rectB) = if (horizontal) {
            Rect(r.left, r.top, r.right, cutCoord) to Rect(r.left, cutCoord, r.right, r.bottom)
        } else {
            Rect(r.left, r.top, cutCoord, r.bottom) to Rect(cutCoord, r.top, r.right, r.bottom)
        }

        val polyA = clipPolygonToRect(original.polygon, rectA).ifEmpty { rectA.toPolygon() }
        val polyB = clipPolygonToRect(original.polygon, rectB).ifEmpty { rectB.toPolygon() }

        return listOf(
            DetectedBubble(
                id = original.id * 10 + 1,
                bounds = rectA,
                polygon = polyA,
                ocrText = null,
                confidence = original.confidence
            ),
            DetectedBubble(
                id = original.id * 10 + 2,
                bounds = rectB,
                polygon = polyB,
                ocrText = null,
                confidence = original.confidence
            )
        )
    }

    private fun clipPolygonToRect(polygon: List<RawPoint>, rect: Rect): List<RawPoint> {
        if (polygon.size < 3) return emptyList()
        var output = polygon
        output = clipEdge(output, { p -> p.x >= rect.left }) { a, b ->
            val t = (rect.left - a.x) / (b.x - a.x + 1e-6f)
            RawPoint(rect.left, a.y + t * (b.y - a.y))
        }
        output = clipEdge(output, { p -> p.x <= rect.right }) { a, b ->
            val t = (rect.right - a.x) / (b.x - a.x + 1e-6f)
            RawPoint(rect.right, a.y + t * (b.y - a.y))
        }
        output = clipEdge(output, { p -> p.y >= rect.top }) { a, b ->
            val t = (rect.top - a.y) / (b.y - a.y + 1e-6f)
            RawPoint(a.x + t * (b.x - a.x), rect.top)
        }
        output = clipEdge(output, { p -> p.y <= rect.bottom }) { a, b ->
            val t = (rect.bottom - a.y) / (b.y - a.y + 1e-6f)
            RawPoint(a.x + t * (b.x - a.x), rect.bottom)
        }
        return output
    }

    private fun clipEdge(
        poly: List<RawPoint>,
        inside: (RawPoint) -> Boolean,
        intersect: (RawPoint, RawPoint) -> RawPoint
    ): List<RawPoint> {
        if (poly.isEmpty()) return emptyList()
        val result = mutableListOf<RawPoint>()
        for (i in poly.indices) {
            val curr = poly[i]
            val prev = poly[(i - 1 + poly.size) % poly.size]
            val currIn = inside(curr)
            val prevIn = inside(prev)
            when {
                currIn && prevIn -> result.add(curr)
                prevIn && !currIn -> result.add(intersect(prev, curr))
                !prevIn && currIn -> {
                    result.add(intersect(prev, curr))
                    result.add(curr)
                }
            }
        }
        return result
    }

    private fun Rect.toPolygon(): List<RawPoint> = listOf(
        RawPoint(left, top),
        RawPoint(right, top),
        RawPoint(right, bottom),
        RawPoint(left, bottom)
    )

    fun isPointInPolygon(x: Float, y: Float, polygon: List<RawPoint>): Boolean {
        if (polygon.size < 3) return false
        var inside = false
        var j = polygon.size - 1
        for (i in polygon.indices) {
            val xi = polygon[i].x
            val yi = polygon[i].y
            val xj = polygon[j].x
            val yj = polygon[j].y
            val denom = (yj - yi).takeIf { abs(it) > 1e-6f } ?: 1e-6f
            val intersect = ((yi > y) != (yj > y)) &&
                (x < (xj - xi) * (y - yi) / denom + xi)
            if (intersect) inside = !inside
            j = i
        }
        return inside
    }
}
