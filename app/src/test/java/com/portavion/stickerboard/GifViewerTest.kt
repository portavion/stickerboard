package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Test

class GifViewerTest {
    @Test
    fun imagesWithinTheLimitKeepTheirSize() {
        assertEquals(320 to 200, fitWithinMaxPx(320, 200, maxPx = 1024))
        assertEquals(1024 to 768, fitWithinMaxPx(1024, 768, maxPx = 1024))
        assertEquals(1024 to 1024, fitWithinMaxPx(1024, 1024, maxPx = 1024))
    }

    @Test
    fun largerImagesShrinkToTheLimitInProportion() {
        assertEquals(1024 to 512, fitWithinMaxPx(2048, 1024, maxPx = 1024))
        assertEquals(768 to 1024, fitWithinMaxPx(1536, 2048, maxPx = 1024))
        assertEquals(1024 to 1024, fitWithinMaxPx(1025, 1025, maxPx = 1024))
    }

    @Test
    fun extremeAspectRatiosKeepAtLeastOnePixel() {
        assertEquals(1024 to 1, fitWithinMaxPx(65535, 1, maxPx = 1024))
        assertEquals(1 to 1024, fitWithinMaxPx(1, 65535, maxPx = 1024))
    }
}
