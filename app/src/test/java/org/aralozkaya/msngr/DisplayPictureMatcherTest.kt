package org.aralozkaya.msngr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayPictureMatcherTest {
    private fun solidGrid(color: Int, size: Int = 1024): IntArray = IntArray(size) { color }

    private fun splitVerticalGrid(topColor: Int, bottomColor: Int, size: Int = 1024): IntArray =
        IntArray(size) { index -> if (index < size / 2) topColor else bottomColor }

    @Test fun identicalPixelsMatch() {
        val pixels = splitVerticalGrid(0xFF104080.toInt(), 0xFFE0B020.toInt())
        assertTrue(pixelsVisuallyMatch(pixels, pixels.copyOf()))
    }

    @Test fun slightCompressionDriftWithinThresholdMatches() {
        val left = splitVerticalGrid(0xFF205090.toInt(), 0xFFD0A030.toInt())
        val right = IntArray(left.size) { index ->
            if (index < left.size / 2) 0xFF285898.toInt() else 0xFFC89838.toInt()
        }
        assertTrue(pixelsVisuallyMatch(left, right))
    }

    @Test fun alphaFlattenedOntoWhiteOrBlackBackgroundMatches() {
        val transparentTop = 0x00000000
        val opaqueBottom = 0xFF336699.toInt()
        val withAlpha = splitVerticalGrid(transparentTop, opaqueBottom)
        val flattenedWhite = splitVerticalGrid(0xFFFFFFFF.toInt(), opaqueBottom)
        val flattenedBlack = splitVerticalGrid(0xFF000000.toInt(), opaqueBottom)
        assertTrue(pixelsVisuallyMatch(withAlpha, flattenedWhite))
        assertTrue(pixelsVisuallyMatch(withAlpha, flattenedBlack))
    }

    @Test fun swappedHalvesWithSameAverageColorDoNotMatch() {
        val left = splitVerticalGrid(0xFF0000FF.toInt(), 0xFFFF0000.toInt())
        val right = splitVerticalGrid(0xFFFF0000.toInt(), 0xFF0000FF.toInt())
        assertFalse(pixelsVisuallyMatch(left, right))
    }

    @Test fun emptyAndMismatchedLengthsDoNotMatch() {
        assertFalse(pixelsVisuallyMatch(intArrayOf(), intArrayOf()))
        assertFalse(pixelsVisuallyMatch(solidGrid(0xFF112233.toInt(), 16), solidGrid(0xFF112233.toInt(), 32)))
    }
}
