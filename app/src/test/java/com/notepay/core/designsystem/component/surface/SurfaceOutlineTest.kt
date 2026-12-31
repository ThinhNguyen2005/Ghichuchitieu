package com.notepay.core.designsystem.component.surface

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SurfaceOutlineTest {
    @Test
    fun semanticSelectionAndErrorSurviveDecorativeOutlineBeingDisabled() {
        val decoration = BorderStroke(0.5.dp, Color.Gray)
        for (semantic in listOf(BorderStroke(1.dp, Color.Blue), BorderStroke(1.dp, Color.Red))) {
            assertEquals(semantic, chooseSurfaceOutline(decorative = decoration, semantic = semantic))
            assertEquals(semantic, chooseSurfaceOutline(decorative = null, semantic = semantic))
        }
    }

    @Test
    fun decorativeOutlineCanBeOmittedWithoutInventingAState() {
        val decoration = BorderStroke(0.5.dp, Color.Gray)
        assertEquals(decoration, chooseSurfaceOutline(decorative = decoration))
        assertNull(chooseSurfaceOutline())
    }
}
