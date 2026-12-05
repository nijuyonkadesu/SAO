package one.njk.sao.floating

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object ImageResampler {
    private const val LOBES = 3
    private const val CHANNELS = 4
    private const val ROWS_PER_CANCELLATION_CHECK = 64

    fun fit(source: Bitmap, edge: Int, ensureActive: () -> Unit = {}): Bitmap {
        val scale = edge.toFloat() / max(source.width, source.height)
        require(scale < 1f) { "Resampler only reduces" }
        val width = scaledDimension(source.width, scale, edge)
        val height = scaledDimension(source.height, scale, edge)
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        val resampled = resample(pixels, source.width, source.height, width, height, ensureActive)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .also { it.setPixels(resampled, 0, width, 0, 0, width, height) }
    }

    private fun scaledDimension(length: Int, scale: Float, limit: Int) =
        max(1, (length * scale).roundToInt()).coerceAtMost(limit)

    private class Taps(val first: IntArray, val count: IntArray, val weights: FloatArray, val stride: Int)

    private fun lanczos(distance: Double): Double {
        val magnitude = abs(distance)
        if (magnitude >= LOBES) return 0.0
        if (magnitude < 1e-9) return 1.0
        val angle = PI * distance
        return LOBES * sin(angle) * sin(angle / LOBES) / (angle * angle)
    }

    private fun tapsFor(sourceLength: Int, targetLength: Int): Taps {
        val ratio = sourceLength.toDouble() / targetLength
        val support = LOBES * ratio
        val stride = ceil(2 * support).toInt() + 2
        val first = IntArray(targetLength)
        val count = IntArray(targetLength)
        val weights = FloatArray(targetLength * stride)
        for (target in 0 until targetLength) {
            val center = (target + 0.5) * ratio
            val firstSource = max(0, floor(center - support + 0.5).toInt())
            val lastSource = min(sourceLength - 1, floor(center + support - 0.5).toInt())
            val raw = DoubleArray(lastSource - firstSource + 1) { lanczos((firstSource + it + 0.5 - center) / ratio) }
            val total = raw.sum()
            raw.forEachIndexed { index, weight -> weights[target * stride + index] = (weight / total).toFloat() }
            first[target] = firstSource
            count[target] = raw.size
        }
        return Taps(first, count, weights, stride)
    }

    private fun resample(source: IntArray, sourceWidth: Int, sourceHeight: Int,
        targetWidth: Int, targetHeight: Int, ensureActive: () -> Unit): IntArray {
        val horizontal = tapsFor(sourceWidth, targetWidth)
        val vertical = tapsFor(sourceHeight, targetHeight)
        val widthReduced = reduceColumns(source, sourceWidth, sourceHeight, targetWidth, horizontal, ensureActive)
        return reduceRows(widthReduced, targetWidth, targetHeight, vertical, ensureActive)
    }

    private fun reduceColumns(source: IntArray, sourceWidth: Int, sourceHeight: Int, targetWidth: Int,
        taps: Taps, ensureActive: () -> Unit): FloatArray {
        val premultiplied = FloatArray(sourceHeight * targetWidth * CHANNELS)
        for (y in 0 until sourceHeight) {
            if (y % ROWS_PER_CANCELLATION_CHECK == 0) ensureActive()
            for (x in 0 until targetWidth) {
                var alpha = 0f; var red = 0f; var green = 0f; var blue = 0f
                for (k in 0 until taps.count[x]) {
                    val weight = taps.weights[x * taps.stride + k]
                    val pixel = source[y * sourceWidth + taps.first[x] + k]
                    val weightedAlpha = (pixel ushr 24) * weight
                    alpha += weightedAlpha
                    red += ((pixel shr 16) and 255) * weightedAlpha / 255f
                    green += ((pixel shr 8) and 255) * weightedAlpha / 255f
                    blue += (pixel and 255) * weightedAlpha / 255f
                }
                val offset = (y * targetWidth + x) * CHANNELS
                premultiplied[offset] = alpha
                premultiplied[offset + 1] = red
                premultiplied[offset + 2] = green
                premultiplied[offset + 3] = blue
            }
        }
        return premultiplied
    }

    private fun reduceRows(premultiplied: FloatArray, width: Int, targetHeight: Int, taps: Taps,
        ensureActive: () -> Unit): IntArray {
        val output = IntArray(width * targetHeight)
        for (y in 0 until targetHeight) {
            if (y % ROWS_PER_CANCELLATION_CHECK == 0) ensureActive()
            for (x in 0 until width) {
                var alpha = 0f; var red = 0f; var green = 0f; var blue = 0f
                for (k in 0 until taps.count[y]) {
                    val weight = taps.weights[y * taps.stride + k]
                    val offset = ((taps.first[y] + k) * width + x) * CHANNELS
                    alpha += premultiplied[offset] * weight
                    red += premultiplied[offset + 1] * weight
                    green += premultiplied[offset + 2] * weight
                    blue += premultiplied[offset + 3] * weight
                }
                output[y * width + x] = straightColor(alpha, red, green, blue)
            }
        }
        return output
    }

    private fun straightColor(premultipliedAlpha: Float, premultipliedRed: Float,
        premultipliedGreen: Float, premultipliedBlue: Float): Int {
        val alpha = premultipliedAlpha.coerceIn(0f, 255f)
        if (alpha < 0.5f) return 0
        val unpremultiply = 255f / alpha
        fun channel(value: Float) = (value * unpremultiply).roundToInt().coerceIn(0, 255)
        return (alpha.roundToInt() shl 24) or (channel(premultipliedRed) shl 16) or
            (channel(premultipliedGreen) shl 8) or channel(premultipliedBlue)
    }
}
