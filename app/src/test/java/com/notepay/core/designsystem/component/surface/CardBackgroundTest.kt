package com.notepay.core.designsystem.component.surface

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.google.common.truth.Truth.assertThat
import kotlin.math.abs
import org.junit.Test

class CardBackgroundTest {

    @Test
    fun `ensureMinSeparation guarantees threshold on black white dark light and mid-gray pairs`() {
        val minSeparation = 0.15f
        val cases = listOf(
            Color.Black to Color.Black,
            Color.White to Color.White,
            Color(0xFF141414) to Color(0xFF141414),
            Color(0xFFF5F5F5) to Color(0xFFF5F5F5),
            Color(0xFF777777) to Color(0xFF777777),
            Color.Black to Color(0xFF1A1A1A),
        )

        cases.forEach { (fg, bg) ->
            val result = fg.ensureMinSeparation(bg, minSeparation = minSeparation)
            assertThat(abs(result.luminance() - bg.luminance())).isAtLeast(minSeparation)
        }

        assertThat(Color.Black.ensureMinSeparation(Color.Black, minSeparation).luminance())
            .isAtLeast(minSeparation)
        assertThat(Color.White.ensureMinSeparation(Color.White, minSeparation).luminance())
            .isAtMost(1f - minSeparation)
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
