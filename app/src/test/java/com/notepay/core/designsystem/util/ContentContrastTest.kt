package com.notepay.core.designsystem.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import com.notepay.core.designsystem.theme.CategoryIconDarkInk
import com.notepay.core.designsystem.theme.getDarkColorScheme
import com.notepay.core.designsystem.theme.getLightColorScheme
import com.notepay.core.designsystem.theme.resolveAppColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentContrastTest {
    @Test
    fun knownRatiosAndAlpha() {
        assertEquals(21f, Color.Black.contrastOn(Color.White), 0.001f)
        assertEquals(1f, Color.Gray.contrastOn(Color.Gray), 0.001f)
        assertEquals(1f, Color.Transparent.contrastOn(Color.White), 0.001f)
        val near = Color(0xFF767676)
        val below = Color(0xFF777777)
        assertTrue(near.contrastOn(Color.White) >= NORMAL_TEXT_CONTRAST)
        assertTrue(below.contrastOn(Color.White) < NORMAL_TEXT_CONTRAST)
        assertEquals(near, near.readableOn(Color.White))
        assertReadable(below, Color.White)
        assertReadable(Color.White.copy(alpha = 0.3f), Color.Black)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownBackground() {
        Color.White.contrastOn(Color.Black.copy(alpha = 0.5f))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnattainableRequestedContrast() {
        Color.Gray.readableOn(Color.Gray, 22f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonFiniteRatio() {
        Color.Gray.readableOn(Color.Gray, Float.NaN)
    }

    @Test
    fun realWalletSwatchesTextAndRoleControlsAcrossThemePalettes() {
        val modes = listOf(false, true)
        val ids = listOf("sand", "emerald", "ocean", "lavender", "ios", "dynamic")
        for (dark in modes) {
            for (id in ids) {
                val scheme = if (dark) getDarkColorScheme(id) else getLightColorScheme(id)
                val colors = resolveAppColors(id, dark, scheme)
                for ((_, swatch) in WalletUiHelper.colorList) {
                    val iconFill = swatch.tintOnSurface(colors.surface, 0.14f)
                    assertEquals(1f, iconFill.alpha, 0f)
                    assertReadable(swatch, iconFill, CONTROL_ICON_CONTRAST)
                    assertReadable(CategoryIconDarkInk, swatch, CONTROL_ICON_CONTRAST)
                }
                for (text in listOf(colors.textPrimary, colors.textSecondary, colors.textMuted, colors.error)) {
                    assertReadable(text, colors.surface)
                }
                assertReadable(colors.sand, colors.surface, CONTROL_ICON_CONTRAST)
                assertReadable(colors.textSecondary, colors.surface, CONTROL_ICON_CONTRAST)
                assertReadable(colors.onSand, colors.sand)
                assertReadable(colors.textSecondary, colors.surfaceSunken)
                // The Home heading, day label and quick-action tiles now paint this opaque surface.
                // Both extreme photo pixels are mechanically irrelevant to the resulting fill.
                for (photo in listOf(Color.Black, Color.White, Color(0xFFFF8800))) {
                    val backing = colors.surface.compositeOver(photo)
                    assertEquals(colors.surface, backing)
                    assertReadable(colors.textSecondary, backing)
                    for (accent in listOf(colors.primary, colors.sand, colors.success, colors.error)) {
                        val fill = accent.tintOnSurface(backing, if (dark) 0.22f else 0.12f)
                        assertReadable(accent, fill, CONTROL_ICON_CONTRAST)
                    }
                }
            }
        }
    }

    private fun assertReadable(
        foreground: Color,
        background: Color,
        minimum: Float = NORMAL_TEXT_CONTRAST,
    ) {
        val adjusted = foreground.readableOn(background, minimum)
        assertTrue("actual contrast ${adjusted.contrastOn(background)} < $minimum on $background", adjusted.contrastOn(background) >= minimum)
    }
}
