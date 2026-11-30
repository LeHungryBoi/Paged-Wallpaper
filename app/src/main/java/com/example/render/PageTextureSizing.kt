package com.example.render

/**
 * Chooses whether a complete page image can be represented by one GPU 2D texture.
 *
 * Keep this check against the backend's actual GL_MAX_TEXTURE_SIZE or Vulkan
 * maxImageDimension2D. Oversized pages use the renderer's legacy split-mode assets.
 */
internal object PageTextureSizing {
    fun canUseSharedTexture(width: Int, height: Int, maxTextureSize: Int): Boolean {
        return width > 0 &&
            height > 0 &&
            maxTextureSize > 0 &&
            width <= maxTextureSize &&
            height <= maxTextureSize
    }
}
