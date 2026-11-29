package org.aralozkaya.msngr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.min

private const val MATCH_GRID_SIZE = 32
private const val MAX_MEAN_CHANNEL_DIFF = 16.0
private const val MAX_MATCHING_PIXEL_CHANNEL_DIFF = 32
private const val MIN_MATCHING_PIXEL_RATIO = 0.85

/**
 * Verifies whether [stored] is a server-reencoded, resized, center-cropped, or
 * first-frame-flattened copy of [uploaded], rather than a different picture.
 */
internal fun matchesUploadedDisplayPicture(uploaded: ByteArray, stored: ByteArray): Boolean {
    if (uploaded.isEmpty() || stored.isEmpty()) return false
    if (uploaded.contentEquals(stored)) return true
    return runCatching {
        val uploadedBitmap = BitmapFactory.decodeByteArray(uploaded, 0, uploaded.size) ?: return@runCatching false
        var storedBitmap: Bitmap? = null
        try {
            if (uploadedBitmap.width <= 0 || uploadedBitmap.height <= 0) return@runCatching false
            storedBitmap = BitmapFactory.decodeByteArray(stored, 0, stored.size) ?: return@runCatching false
            if (storedBitmap.width <= 0 || storedBitmap.height <= 0) return@runCatching false
            val storedPixels = sampleToGrid(storedBitmap, cropSquare = false)
            val uploadedPixels = sampleToGrid(uploadedBitmap, cropSquare = false)
            if (pixelsVisuallyMatch(uploadedPixels, storedPixels)) return@runCatching true
            if (uploadedBitmap.width != uploadedBitmap.height && storedBitmap.width == storedBitmap.height) {
                val croppedPixels = sampleToGrid(uploadedBitmap, cropSquare = true)
                return@runCatching pixelsVisuallyMatch(croppedPixels, storedPixels)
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

private fun sampleToGrid(bitmap: Bitmap, cropSquare: Boolean): IntArray {
    val grid = Bitmap.createBitmap(MATCH_GRID_SIZE, MATCH_GRID_SIZE, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(grid)
        val srcRect = if (cropSquare) {
            val edge = min(bitmap.width, bitmap.height)
            val left = (bitmap.width - edge) / 2
            val top = (bitmap.height - edge) / 2
            Rect(left, top, left + edge, top + edge)
        } else {
            Rect(0, 0, bitmap.width, bitmap.height)
        }
        canvas.drawBitmap(
            bitmap,
            srcRect,
            Rect(0, 0, MATCH_GRID_SIZE, MATCH_GRID_SIZE),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        return IntArray(MATCH_GRID_SIZE * MATCH_GRID_SIZE).also { pixels ->
            grid.getPixels(pixels, 0, MATCH_GRID_SIZE, 0, 0, MATCH_GRID_SIZE, MATCH_GRID_SIZE)
        }
    } finally {
        grid.recycle()
    }
}
