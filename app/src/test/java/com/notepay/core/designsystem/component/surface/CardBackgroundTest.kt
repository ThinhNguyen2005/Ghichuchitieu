package com.notepay.core.designsystem.component.surface

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.google.common.truth.Truth.assertThat
import kotlin.math.abs
import org.junit.Test

class CardBackgroundTest {

    @Test
    fun `ensureMinSeparation pushes matching colors apart on both dark and light backgrounds`() {
        val darkBg = Color(0xFF141414)
        val separatedOnDark = darkBg.ensureMinSeparation(darkBg, minSeparation = 0.15f)
        assertThat(separatedOnDark.luminance()).isGreaterThan(darkBg.luminance())

        val lightBg = Color(0xFFF5F5F5)
        val separatedOnLight = lightBg.ensureMinSeparation(lightBg, minSeparation = 0.15f)
        assertThat(separatedOnLight.luminance()).isLessThan(lightBg.luminance())
    }

    @Test
    fun `ensureMinSeparation leaves sufficiently separated colors unchanged`() {
        val darkBg = Color(0xFF101010)
        val brightAccent = Color(0xFFFFFFFF)
        val result = brightAccent.ensureMinSeparation(darkBg, minSeparation = 0.15f)
        assertThat(result).isEqualTo(brightAccent)
        assertThat(abs(result.luminance() - darkBg.luminance())).isAtLeast(0.15f)
    }
}
