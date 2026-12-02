package org.aralozkaya.msngr

import org.junit.Assert.assertEquals
import org.junit.Test

class ShortcutAvatarTest {
    @Test
    fun squarePhotoFillsAdaptiveViewportAndFullBleed() {
        for (edge in listOf(96, 384)) {
            val layout = adaptiveAvatarPhotoLayout(photoWidth = edge, photoHeight = edge)

            assertEquals(32f, layout.destLeft, 0.001f)
            assertEquals(32f, layout.destTop, 0.001f)
            assertEquals(160f, layout.destRight, 0.001f)
            assertEquals(160f, layout.destBottom, 0.001f)
            assertEquals(0f, layout.bleedLeft, 0.001f)
            assertEquals(0f, layout.bleedTop, 0.001f)
            assertEquals(192f, layout.bleedRight, 0.001f)
            assertEquals(192f, layout.bleedBottom, 0.001f)
        }
    }

    @Test
    fun landscapePhotoFitsWidthAndBleedsOnlyHorizontally() {
        val layout = adaptiveAvatarPhotoLayout(photoWidth = 200, photoHeight = 100)

        assertEquals(32f, layout.destLeft, 0.001f)
        assertEquals(64f, layout.destTop, 0.001f)
        assertEquals(160f, layout.destRight, 0.001f)
        assertEquals(128f, layout.destBottom, 0.001f)
        assertEquals(0f, layout.bleedLeft, 0.001f)
        assertEquals(64f, layout.bleedTop, 0.001f)
        assertEquals(192f, layout.bleedRight, 0.001f)
        assertEquals(128f, layout.bleedBottom, 0.001f)
    }

    @Test
    fun portraitPhotoFitsHeightAndBleedsOnlyVertically() {
        val layout = adaptiveAvatarPhotoLayout(photoWidth = 100, photoHeight = 200)

        assertEquals(64f, layout.destLeft, 0.001f)
        assertEquals(32f, layout.destTop, 0.001f)
        assertEquals(128f, layout.destRight, 0.001f)
        assertEquals(160f, layout.destBottom, 0.001f)
        assertEquals(64f, layout.bleedLeft, 0.001f)
        assertEquals(0f, layout.bleedTop, 0.001f)
        assertEquals(128f, layout.bleedRight, 0.001f)
        assertEquals(192f, layout.bleedBottom, 0.001f)
    }
}
