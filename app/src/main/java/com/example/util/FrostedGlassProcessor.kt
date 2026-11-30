package com.example.util

import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * CPU-side micro-normal approximation for frosted glass.
 *
 * The wallpaper backdrop is blurred before it reaches this processor. A deterministic, multi-scale
 * roughness field then locally displaces those samples and adds restrained surface grain. This is
 * done once while preparing the wallpaper bitmap, never during live wallpaper frames.
 */
object FrostedGlassProcessor {
    private const val REFRACTION_STRENGTH = 20f
    private const val MICRO_GRAIN_STRENGTH = 24f
    private val heightFieldLock = Any()
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedHeightField: FloatArray? = null

    fun createRefractedCopy(source: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        require(width >= 2 && height >= 2) { "Frosted glass input must be at least 2x2 pixels" }
        val pixelCount = width * height
        val sourcePixels = IntArray(pixelCount)
        val outputPixels = IntArray(pixelCount)
        source.getPixels(sourcePixels, 0, width, 0, 0, width, height)
        val heightField = heightFieldFor(width, height)

        for (y in 0 until height) {
            val row = y * width
            val topRow = (y - 1).coerceAtLeast(0) * width
            val bottomRow = (y + 1).coerceAtMost(height - 1) * width
            for (x in 0 until width) {
                val index = row + x
                val left = row + (x - 1).coerceAtLeast(0)
                val right = row + (x + 1).coerceAtMost(width - 1)
                val above = topRow + x
                val below = bottomRow + x

                // The height-field gradient approximates a normal map and bends the sampled image.
                val roughness = 0.78f + heightField[index] * 0.44f
                val offsetX = (heightField[right] - heightField[left]) * REFRACTION_STRENGTH * roughness
                val offsetY = (heightField[below] - heightField[above]) * REFRACTION_STRENGTH * roughness
                val refracted = sampleBilinear(
                    sourcePixels, width, height, x + offsetX, y + offsetY
                )

                // Surface luminance variation keeps the frost visible over a strongly blurred image.
                val grain = ((heightField[index] - 0.5f) * MICRO_GRAIN_STRENGTH).roundToInt()
                outputPixels[index] = addNeutralGrain(refracted, grain)
            }
        }

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(outputPixels, 0, width, 0, 0, width, height)
        }
    }

    private fun heightFieldFor(width: Int, height: Int): FloatArray =
        synchronized(heightFieldLock) {
            cachedHeightField?.takeIf { cachedWidth == width && cachedHeight == height }
                ?: createHeightField(width, height).also {
                    cachedWidth = width
                    cachedHeight = height
                    cachedHeightField = it
                }
        }

    private fun createHeightField(width: Int, height: Int): FloatArray {
        val fineNoise = FloatArray(width * height)
        var seed = 0x5DEECE66DL
        for (index in fineNoise.indices) {
            seed = (seed * 0x5DEECE66DL + 0xBL) and ((1L shl 48) - 1L)
            fineNoise[index] = ((seed ushr 16) and 0xFFL).toFloat() / 255f
        }
        val mediumNoise = boxBlur(fineNoise, width, height, radius = 2)
        val broadNoise = boxBlur(mediumNoise, width, height, radius = 7)
        for (index in mediumNoise.indices) {
            mediumNoise[index] =
                fineNoise[index] * 0.58f +
                mediumNoise[index] * 0.30f +
                broadNoise[index] * 0.12f
        }
        return mediumNoise
    }

    private fun boxBlur(source: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        val horizontal = FloatArray(source.size)
        val output = FloatArray(source.size)
        val windowSize = (radius * 2 + 1).toFloat()
        for (y in 0 until height) {
            val row = y * width
            var sum = 0f
            for (offset in -radius..radius) sum += source[row + offset.coerceIn(0, width - 1)]
            for (x in 0 until width) {
                horizontal[row + x] = sum / windowSize
                val removeX = (x - radius).coerceIn(0, width - 1)
                val addX = (x + radius + 1).coerceIn(0, width - 1)
                sum += source[row + addX] - source[row + removeX]
            }
        }
        for (x in 0 until width) {
            var sum = 0f
            for (offset in -radius..radius) sum += horizontal[offset.coerceIn(0, height - 1) * width + x]
            for (y in 0 until height) {
                output[y * width + x] = sum / windowSize
                val removeY = (y - radius).coerceIn(0, height - 1)
                val addY = (y + radius + 1).coerceIn(0, height - 1)
                sum += horizontal[addY * width + x] - horizontal[removeY * width + x]
            }
        }
        return output
    }

    private fun sampleBilinear(pixels: IntArray, width: Int, height: Int, x: Float, y: Float): Int {
        val px = x.coerceIn(0f, (width - 1).toFloat())
        val py = y.coerceIn(0f, (height - 1).toFloat())
        val x0 = px.toInt()
        val y0 = py.toInt()
        val x1 = (x0 + 1).coerceAtMost(width - 1)
        val y1 = (y0 + 1).coerceAtMost(height - 1)
        val fx = px - x0
        val fy = py - y0
        val c00 = pixels[y0 * width + x0]
        val c10 = pixels[y0 * width + x1]
        val c01 = pixels[y1 * width + x0]
        val c11 = pixels[y1 * width + x1]
        return (
            (bilinearChannel(c00, c10, c01, c11, 24, fx, fy) shl 24) or
            (bilinearChannel(c00, c10, c01, c11, 16, fx, fy) shl 16) or
            (bilinearChannel(c00, c10, c01, c11, 8, fx, fy) shl 8) or
            bilinearChannel(c00, c10, c01, c11, 0, fx, fy)
        )
    }

    private fun bilinearChannel(c00: Int, c10: Int, c01: Int, c11: Int, shift: Int, fx: Float, fy: Float): Int {
        val tl = (c00 ushr shift) and 0xFF
        val tr = (c10 ushr shift) and 0xFF
        val bl = (c01 ushr shift) and 0xFF
        val br = (c11 ushr shift) and 0xFF
        val top = tl + (tr - tl) * fx
        val bottom = bl + (br - bl) * fx
        return (top + (bottom - top) * fy).roundToInt().coerceIn(0, 255)
    }

    private fun addNeutralGrain(color: Int, amount: Int): Int {
        val alpha = (color ushr 24) and 0xFF
        val red = (((color ushr 16) and 0xFF) + amount).coerceIn(0, 255)
        val green = (((color ushr 8) and 0xFF) + amount).coerceIn(0, 255)
        val blue = ((color and 0xFF) + amount).coerceIn(0, 255)
        return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
    }
}
