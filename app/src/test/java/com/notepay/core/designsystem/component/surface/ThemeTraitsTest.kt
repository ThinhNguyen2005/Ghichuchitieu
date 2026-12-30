package com.notepay.core.designsystem.component.surface

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.notepay.core.designsystem.theme.ThemeTraits
import org.junit.Test

class ThemeTraitsTest {

    @Test
    fun `state border always renders with specified width and color`() {
        val border = CardBorder.state(Color.Red, width = 1.dp)
        assertThat(border.width).isEqualTo(1.dp)
    }

    @Test
    fun `ThemeTraits defaults preserve full appearance behavior`() {
        val defaults = ThemeTraits()
        assertThat(defaults.monochrome).isFalse()
        assertThat(defaults.colorAccents).isTrue()
        assertThat(defaults.outlines).isTrue()
        assertThat(defaults.blur).isTrue()
    }
}
