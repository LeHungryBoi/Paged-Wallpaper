package com.example.render

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageTextureSizingTest {

    @Test
    fun acceptsAnImageAtTheDeviceTextureLimit() {
        assertTrue(PageTextureSizing.canUseSharedTexture(8192, 4096, 8192))
    }

    @Test
    fun rejectsAnImageWhenEitherDimensionExceedsTheLimit() {
        assertFalse(PageTextureSizing.canUseSharedTexture(8193, 4096, 8192))
        assertFalse(PageTextureSizing.canUseSharedTexture(4096, 8193, 8192))
    }

    @Test
    fun rejectsInvalidDimensionsAndUnknownDeviceLimits() {
        assertFalse(PageTextureSizing.canUseSharedTexture(0, 100, 8192))
        assertFalse(PageTextureSizing.canUseSharedTexture(100, -1, 8192))
        assertFalse(PageTextureSizing.canUseSharedTexture(100, 100, 0))
    }
}
