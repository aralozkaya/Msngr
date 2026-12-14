package org.aralozkaya.msngr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.Rect
import org.aralozkaya.msngr.protocol.DisplayPictureFormat
import org.aralozkaya.msngr.protocol.DisplayPictureLimits
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val MATCH_GRID_SIZE = 32
private const val MAX_MEAN_CHANNEL_DIFF = 16.0
private const val MAX_MATCHING_PIXEL_CHANNEL_DIFF = 32
private const val MIN_MATCHING_PIXEL_RATIO = 0.85

private enum class GridFit { STRETCH, CROP_SQUARE, FIT_SQUARE }

@Suppress("DEPRECATION") // Movie composites frame 0 onto the GIF's logical screen.
private fun decodeFirstFrameBitmap(bytes: ByteArray): Bitmap? {
    if (DisplayPictureFormat.detect(bytes) == DisplayPictureFormat.GIF) {
        val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
        if (movie != null && movie.width() > 0 && movie.height() > 0) {
            val bitmap = Bitmap.createBitmap(movie.width(), movie.height(), Bitmap.Config.ARGB_8888)
            movie.setTime(0)
            movie.draw(Canvas(bitmap), 0f, 0f)
            return bitmap
        }
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}

/**
 * Re-encodes a non-PNG display picture (JPEG, BMP, or first frame of GIF) as a PNG within
 * [maxBytes] and [maxPixels] for servers that only serve or prioritize `.png` roaming tiles.
 */
internal fun encodeRoamingDisplayPicturePng(
    bytes: ByteArray,
    maxBytes: Int = DisplayPictureLimits.MAX_BYTES,
    maxPixels: Long = DisplayPictureLimits.MAX_PIXELS,
): ByteArray? {
    if (bytes.isEmpty() || maxBytes <= 0 || maxPixels <= 0) return null
    return runCatching {
        val decoded = decodeFirstFrameBitmap(bytes) ?: return@runCatching null
        try {
            if (decoded.width <= 0 || decoded.height <= 0) return@runCatching null
            if (decoded.width.toLong() * decoded.height <= maxPixels) {
                compressPng(decoded)?.takeIf { it.size <= maxBytes }?.let { return@runCatching it }
            }
            val longest = max(decoded.width, decoded.height)
            var low = 1
            var high = if (decoded.width.toLong() * decoded.height > maxPixels) {
                (longest * sqrt(maxPixels.toDouble() / (decoded.width.toLong() * decoded.height)))
                    .toInt()
                    .coerceIn(1, longest)
            } else {
                (longest - 1).coerceAtLeast(1)
            }
            var best: ByteArray? = null
            while (low <= high) {
                val edge = (low + high) / 2
                val width = (decoded.width.toLong() * edge / longest).toInt().coerceAtLeast(1)
                val height = (decoded.height.toLong() * edge / longest).toInt().coerceAtLeast(1)
                if (width.toLong() * height > maxPixels) {
                    high = edge - 1
                    continue
                }
                val scaled = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val candidate = try {
                    Canvas(scaled).drawBitmap(
                        decoded,
                        null,
                        Rect(0, 0, width, height),
                        Paint(Paint.FILTER_BITMAP_FLAG),
                    )
                    compressPng(scaled)
                } finally {
                    scaled.recycle()
                }
                if (candidate != null && candidate.size <= maxBytes) {
                    best = candidate
                    low = edge + 1
                } else {
                    high = edge - 1
                }
            }
            best
        } finally {
            decoded.recycle()
        }
    }.getOrNull()
}

private fun compressPng(bitmap: Bitmap): ByteArray? = ByteArrayOutputStream().use { output ->
    if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) output.toByteArray() else null
}

/**
 * Verifies whether [stored] is a server-reencoded, resized, center-cropped, or
 * first-frame-flattened copy of [uploaded], rather than a different picture.
 */
internal fun matchesUploadedDisplayPicture(uploaded: ByteArray, stored: ByteArray): Boolean {
    if (uploaded.isEmpty() || stored.isEmpty()) return false
    if (uploaded.contentEquals(stored)) return true
    return runCatching {
        val uploadedBitmap = decodeFirstFrameBitmap(uploaded) ?: return@runCatching false
        var storedBitmap: Bitmap? = null
        try {
            if (uploadedBitmap.width <= 0 || uploadedBitmap.height <= 0) return@runCatching false
            storedBitmap = decodeFirstFrameBitmap(stored) ?: return@runCatching false
            if (storedBitmap.width <= 0 || storedBitmap.height <= 0) return@runCatching false
            val storedPixels = sampleToGrid(storedBitmap, GridFit.STRETCH)
            val uploadedPixels = sampleToGrid(uploadedBitmap, GridFit.STRETCH)
            if (pixelsVisuallyMatch(uploadedPixels, storedPixels)) return@runCatching true
            if (uploadedBitmap.width != uploadedBitmap.height && storedBitmap.width == storedBitmap.height) {
                val croppedPixels = sampleToGrid(uploadedBitmap, GridFit.CROP_SQUARE)
                if (pixelsVisuallyMatch(croppedPixels, storedPixels)) return@runCatching true
                val fittedPixels = sampleToGrid(uploadedBitmap, GridFit.FIT_SQUARE)
                return@runCatching pixelsVisuallyMatch(fittedPixels, storedPixels)
            }
            false
        } finally {
            uploadedBitmap.recycle()
            storedBitmap?.recycle()
        }
    }.getOrDefault(false)
}

internal fun pixelsVisuallyMatch(left: IntArray, right: IntArray): Boolean {
    if (left.isEmpty() || left.size != right.size) return false
    for (bg in intArrayOf(0, 255)) {
        var totalChannelDiff = 0L
        var matchingPixels = 0
        for (index in left.indices) {
            val l = left[index]
            val r = right[index]
            val lAlpha = (l ushr 24) and 0xFF
            val rAlpha = (r ushr 24) and 0xFF
            val rDiff = abs(compositeChannel((l ushr 16) and 0xFF, lAlpha, bg) - compositeChannel((r ushr 16) and 0xFF, rAlpha, bg))
            val gDiff = abs(compositeChannel((l ushr 8) and 0xFF, lAlpha, bg) - compositeChannel((r ushr 8) and 0xFF, rAlpha, bg))
            val bDiff = abs(compositeChannel(l and 0xFF, lAlpha, bg) - compositeChannel(r and 0xFF, rAlpha, bg))
            val pixelDiff = rDiff + gDiff + bDiff
            totalChannelDiff += pixelDiff
            if (pixelDiff <= MAX_MATCHING_PIXEL_CHANNEL_DIFF * 3) matchingPixels++
        }
        val meanChannelDiff = totalChannelDiff.toDouble() / (left.size * 3)
        val matchingRatio = matchingPixels.toDouble() / left.size
        if (meanChannelDiff <= MAX_MEAN_CHANNEL_DIFF && matchingRatio >= MIN_MATCHING_PIXEL_RATIO) {
            return true
        }
    }
    return false
}

private fun compositeChannel(channel: Int, alpha: Int, background: Int): Int =
    (channel * alpha + background * (255 - alpha) + 127) / 255

private fun sampleToGrid(bitmap: Bitmap, fit: GridFit): IntArray {
    val grid = Bitmap.createBitmap(MATCH_GRID_SIZE, MATCH_GRID_SIZE, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(grid)
        val (srcRect, dstRect) = when (fit) {
            GridFit.STRETCH -> Rect(0, 0, bitmap.width, bitmap.height) to
                Rect(0, 0, MATCH_GRID_SIZE, MATCH_GRID_SIZE)
            GridFit.CROP_SQUARE -> {
                val edge = min(bitmap.width, bitmap.height)
                val left = (bitmap.width - edge) / 2
                val top = (bitmap.height - edge) / 2
                Rect(left, top, left + edge, top + edge) to
                    Rect(0, 0, MATCH_GRID_SIZE, MATCH_GRID_SIZE)
            }
            GridFit.FIT_SQUARE -> {
                val scale = min(
                    MATCH_GRID_SIZE.toFloat() / bitmap.width,
                    MATCH_GRID_SIZE.toFloat() / bitmap.height,
                )
                val targetW = (bitmap.width * scale).roundToInt().coerceIn(1, MATCH_GRID_SIZE)
                val targetH = (bitmap.height * scale).roundToInt().coerceIn(1, MATCH_GRID_SIZE)
                val left = (MATCH_GRID_SIZE - targetW) / 2
                val top = (MATCH_GRID_SIZE - targetH) / 2
                Rect(0, 0, bitmap.width, bitmap.height) to
                    Rect(left, top, left + targetW, top + targetH)
            }
        }
        canvas.drawBitmap(
            bitmap,
            srcRect,
            dstRect,
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        return IntArray(MATCH_GRID_SIZE * MATCH_GRID_SIZE).also { pixels ->
            grid.getPixels(pixels, 0, MATCH_GRID_SIZE, 0, 0, MATCH_GRID_SIZE, MATCH_GRID_SIZE)
        }
    } finally {
        grid.recycle()
    }
}
