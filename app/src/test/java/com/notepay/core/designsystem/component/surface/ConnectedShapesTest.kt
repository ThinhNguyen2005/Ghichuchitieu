package com.notepay.core.designsystem.component.surface

import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ConnectedShapesTest {

    @Test
    fun `verticalItemShape returns single, top, middle, and bottom shapes accurately`() {
        val shapes = ConnectedShapes.of(20.dp)

        assertThat(shapes.verticalItemShape(0, 1)).isSameInstanceAs(shapes.single)
        assertThat(shapes.verticalItemShape(0, 3)).isSameInstanceAs(shapes.top)
        assertThat(shapes.verticalItemShape(1, 3)).isSameInstanceAs(shapes.middle)
        assertThat(shapes.verticalItemShape(2, 3)).isSameInstanceAs(shapes.bottom)
    }

    @Test
    fun `horizontalItemShape returns single, leading, middle, and trailing shapes accurately`() {
        val shapes = ConnectedShapes.of(20.dp)

        assertThat(shapes.horizontalItemShape(0, 1)).isSameInstanceAs(shapes.single)
        assertThat(shapes.horizontalItemShape(0, 4)).isSameInstanceAs(shapes.leading)
        assertThat(shapes.horizontalItemShape(1, 4)).isSameInstanceAs(shapes.middle)
        assertThat(shapes.horizontalItemShape(3, 4)).isSameInstanceAs(shapes.trailing)
    }
}
