package com.example

import com.example.data.model.PageItem
import com.example.service.WallpaperColorHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperColorHelperUnitTest {

    @Test
    fun decideHintsNeverAllowsDarkTextInSystemDarkModeEvenOnBrightPage() {
        val lightPage = PageItem(pageIndex = 0, isAlreadyDark = false)

        val darkModeDecision = WallpaperColorHelper.decideHints(
            page = lightPage,
            isDarkened = false,
            topBandLuminance = 0.98f,
            overallLuminance = 0.98f,
            isSystemDarkMode = true
        )
        assertFalse(darkModeDecision.allowDarkTextHint)
        assertTrue(darkModeDecision.suggestDarkThemeHint)

        val lightModeDecision = WallpaperColorHelper.decideHints(
            page = lightPage,
            isDarkened = false,
            topBandLuminance = 0.98f,
            overallLuminance = 0.98f,
            isSystemDarkMode = false
        )
        assertTrue(lightModeDecision.allowDarkTextHint)
        assertFalse(lightModeDecision.suggestDarkThemeHint)
    }

    @Test
    fun colorStateKeyIsInvariantAcrossPagesInSystemDarkMode() {
        val page0Key = WallpaperColorHelper.colorStateKey(
            isSystemDarkMode = true,
            pageIndex = 0,
            isAlreadyDark = false,
            isDarkened = false,
            bitmapGeneration = 1L,
            darkenedGeneration = 1L
        )
        val page1Key = WallpaperColorHelper.colorStateKey(
            isSystemDarkMode = true,
            pageIndex = 1,
            isAlreadyDark = true,
            isDarkened = true,
            bitmapGeneration = 9L,
            darkenedGeneration = 5L
        )
        assertEquals(page0Key, page1Key)

        val lightPage0Key = WallpaperColorHelper.colorStateKey(
            isSystemDarkMode = false,
            pageIndex = 0,
            isAlreadyDark = false,
            isDarkened = false,
            bitmapGeneration = 1L,
            darkenedGeneration = 1L
        )
        val lightPage1Key = WallpaperColorHelper.colorStateKey(
            isSystemDarkMode = false,
            pageIndex = 1,
            isAlreadyDark = false,
            isDarkened = false,
            bitmapGeneration = 1L,
            darkenedGeneration = 1L
        )
        assertNotEquals(page0Key, lightPage0Key)
        assertNotEquals(lightPage0Key, lightPage1Key)
    }
}
