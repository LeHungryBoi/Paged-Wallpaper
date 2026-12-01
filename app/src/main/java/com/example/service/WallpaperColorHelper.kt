package com.example.service

import android.app.WallpaperColors
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.data.model.CalibrationConfig
import com.example.data.model.PageItem
import kotlin.math.abs

/**
 * Keeps system-bar text color fixed by Android's system theme, never by wallpaper content.
 */
object WallpaperColorHelper {

    private const val FIXED_DARK_PRIMARY_COLOR = 0xFF121622.toInt()
    private const val FIXED_LIGHT_PRIMARY_COLOR = 0xFFF5F7FA.toInt()

    data class ColorStateKey(
        val isSystemDarkMode: Boolean,
        val pageIndex: Int,
        val isAlreadyDark: Boolean,
        val isDarkened: Boolean,
        val bitmapGeneration: Long,
        val darkenedGeneration: Long
    )

    data class ColorHintDecision(
        val allowDarkTextHint: Boolean,
        val suggestDarkThemeHint: Boolean
    )

    fun colorStateKey(
        isSystemDarkMode: Boolean,
        pageIndex: Int,
        isAlreadyDark: Boolean,
        isDarkened: Boolean,
        bitmapGeneration: Long,
        darkenedGeneration: Long
    ): ColorStateKey = ColorStateKey(
        isSystemDarkMode = isSystemDarkMode,
        pageIndex = -1,
        isAlreadyDark = false,
        isDarkened = false,
        bitmapGeneration = 0L,
        darkenedGeneration = 0L
    )

    fun nearestPageIndex(offset: Float, calibration: CalibrationConfig): Int {
        val count = calibration.pageCount.coerceAtLeast(1)
        val anchors = if (calibration.customOffsets.size >= count) {
            calibration.customOffsets.take(count)
        } else {
            List(count) { index ->
                if (count <= 1) 0f else index.toFloat() / (count - 1).toFloat()
            }
        }
        var bestIndex = 0
        var bestDistance = Float.MAX_VALUE
        anchors.forEachIndexed { index, anchor ->
            val distance = abs(offset.coerceIn(0f, 1f) - anchor)
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = index
            }
        }
        return bestIndex
    }

    /**
     * Status-bar text follows system theme only:
     * dark mode = white text; light mode = dark text.
     * Wallpaper brightness, page flags and dimming are deliberately ignored.
     */
    fun decideHints(
        page: PageItem?,
        isDarkened: Boolean,
        topBandLuminance: Float,
        overallLuminance: Float,
        isSystemDarkMode: Boolean = false
    ): ColorHintDecision = ColorHintDecision(
        allowDarkTextHint = !isSystemDarkMode,
        suggestDarkThemeHint = isSystemDarkMode
    )

    /**
     * Samples the top status-bar band (top 14%) and overall bitmap luminance.
     * Returns Pair(topBandLuminance, overallLuminance) in 0f..1f.
     */
    fun sampleTopAndOverallLuminance(bitmap: Bitmap): Pair<Float, Float> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0.2f to 0.2f

        val topBandHeight = (h * 0.14f).toInt().coerceIn(1, h)
        val stepX = (w / 16).coerceAtLeast(1)
        val stepTopY = (topBandHeight / 6).coerceAtLeast(1)
        val stepAllY = (h / 16).coerceAtLeast(1)

        var topSum = 0.0
        var topCount = 0
        var y = 0
        while (y < topBandHeight) {
            var x = 0
            while (x < w) {
                topSum += pixelLuminance(bitmap.getPixel(x, y))
                topCount++
                x += stepX
            }
            y += stepTopY
        }

        var allSum = 0.0
        var allCount = 0
        y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                allSum += pixelLuminance(bitmap.getPixel(x, y))
                allCount++
                x += stepX
            }
            y += stepAllY
        }

        val topLum = if (topCount > 0) (topSum / topCount).toFloat() else 0.2f
        val allLum = if (allCount > 0) (allSum / allCount).toFloat() else 0.2f
        return topLum to allLum
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    fun computeWallpaperColors(
        bitmap: Bitmap?,
        page: PageItem?,
        isDarkened: Boolean,
        isSystemDarkMode: Boolean = false
    ): WallpaperColors {
        // A constant palette prevents Android from re-evaluating status-bar contrast
        // as the launcher scrolls between pages with different wallpaper colors.
        val primary = Color.valueOf(
            if (isSystemDarkMode) FIXED_DARK_PRIMARY_COLOR else FIXED_LIGHT_PRIMARY_COLOR
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hints = if (isSystemDarkMode) {
                WallpaperColors.HINT_SUPPORTS_DARK_THEME
            } else {
                WallpaperColors.HINT_SUPPORTS_DARK_TEXT
            }
            WallpaperColors(primary, null, null, hints)
        } else {
            WallpaperColors(primary, null, null)
        }
    }

    private fun pixelLuminance(pixel: Int): Double {
        val r = Color.red(pixel) / 255.0
        val g = Color.green(pixel) / 255.0
        val b = Color.blue(pixel) / 255.0
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
}
