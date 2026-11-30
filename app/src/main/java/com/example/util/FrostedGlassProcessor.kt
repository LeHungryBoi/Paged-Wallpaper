package com.example.util

import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * CPU-side micro-normal approximation for frosted glass.
 *
 * The backdrop is blurred before it reaches this processor. A deterministic, multi-scale
 * roughness field then locally refracts those samples. Correlated value noise creates rounded,
 * irregular micro-bumps instead of a flat layer of random pixel grain.
 */
object FrostedGlassProcessor {
    private const val REFRACTION_STRENGTH = 38f
    private const val MICRO_GRAIN_STRENGTH = 20f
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

                val roughness = 0.78f + heightField[index] * 0.44f
                val offsetX = (heightField[right] - heightField[left]) * REFRACTION_STRENGTH * roughness
                val offsetY = (heightField[below] - heightField[above]) * REFRACTION_STRENGTH * roughness
                val refracted = sampleBilinear(
                    sourcePixels, width, height, x + offsetX, y + offsetY
                )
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
        // Keep the correlated, rounded surface from the refined version, but move all
        // feature sizes down: the old 5px/13px layers read as ridges at wallpaper scale.
        val fine = createValueNoise(width, height, cellSize = 1, seed = 12345L)
        val medium = createValueNoise(width, height, cellSize = 2, seed = 23456L)
        val broad = createValueNoise(width, height, cellSize = 4, seed = 34567L)

        // Bring back a restrained amount of the original high-frequency random grain.
        // It breaks up the smooth value-noise look without turning the surface into film grain.
        val originalFineGrain = FloatArray(width * height)
        var seed = 0x5DEECE66DL
        for (index in originalFineGrain.indices) {
            seed = (seed * 0x5DEECE66DL + 0xBL) and ((1L shl 48) - 1L)
            originalFineGrain[index] = ((seed ushr 16) and 0xFFL).toFloat() / 255f
        }

        return FloatArray(width * height) { index ->
            fine[index] * 0.43f +
                medium[index] * 0.27f +
                broad[index] * 0.12f +
                originalFineGrain[index] * 0.18f
        }
    }

    /** Smooth, tile-free value noise. Cell sizes are measured in output pixels. */
    private fun createValueNoise(
        width: Int,
        height: Int,
        cellSize: Int,
        seed: Long
    ): FloatArray {
        val gridWidth = width / cellSize + 2
        val gridHeight = height / cellSize + 2
        val lattice = FloatArray(gridWidth * gridHeight)
        for (gridY in 0 until gridHeight) {
            for (gridX in 0 until gridWidth) {
                lattice[gridY * gridWidth + gridX] = hashNoise(gridX, gridY, seed)
            }
        }

        val output = FloatArray(width * height)
        for (y in 0 until height) {
            val gridY = y / cellSize
            val fractionY = smoothStep((y % cellSize).toFloat() / cellSize)
            val row = y * width
            val latticeRow = gridY * gridWidth
            val nextLatticeRow = (gridY + 1) * gridWidth
            for (x in 0 until width) {
                val gridX = x / cellSize
                val fractionX = smoothStep((x % cellSize).toFloat() / cellSize)
                val topLeft = lattice[latticeRow + gridX]
                val topRight = lattice[latticeRow + gridX + 1]
                val bottomLeft = lattice[nextLatticeRow + gridX]
                val bottomRight = lattice[nextLatticeRow + gridX + 1]
                val top = topLeft + (topRight - topLeft) * fractionX
                val bottom = bottomLeft + (bottomRight - bottomLeft) * fractionX
                output[row + x] = top + (bottom - top) * fractionY
            }
        }
        return output
    }

    private fun hashNoise(x: Int, y: Int, seed: Long): Float {
        var value = seed xor (x.toLong() * -7046029254386353131L) xor
            (y.toLong() * -4417276706812531889L)
        value = (value xor (value ushr 30)) * -4658895280553007687L
        value = (value xor (value ushr 27)) * -7723592293110705685L
        value = value xor (value ushr 31)
        return ((value ushr 40) and 0xFFFFFFL).toFloat() / 16777215f
    }

    private fun smoothStep(value: Float): Float = value * value * (3f - 2f * value)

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
        val topLeft = (c00 ushr shift) and 0xFF
        val topRight = (c10 ushr shift) and 0xFF
        val bottomLeft = (c01 ushr shift) and 0xFF
        val bottomRight = (c11 ushr shift) and 0xFF
        val top = topLeft + (topRight - topLeft) * fx
        val bottom = bottomLeft + (bottomRight - bottomLeft) * fx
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
