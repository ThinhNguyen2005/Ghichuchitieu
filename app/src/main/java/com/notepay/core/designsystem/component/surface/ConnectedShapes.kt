package com.notepay.core.designsystem.component.surface

import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val ConnectedInnerCorner = CornerSize(4.dp)

/**
 * Generates cohesive corner shapes for grouped lists and segmented controls: large [outer]
 * corners on group boundaries and tight 4dp inner corners where adjacent members meet.
 */
@Immutable
class ConnectedShapes private constructor(outer: CornerSize) {
    val single: Shape = RoundedCornerShape(outer)

    val leading: Shape = RoundedCornerShape(
        topStart = outer,
        bottomStart = outer,
        topEnd = ConnectedInnerCorner,
        bottomEnd = ConnectedInnerCorner,
    )
    val middle: Shape = RoundedCornerShape(ConnectedInnerCorner)
    val trailing: Shape = RoundedCornerShape(
        topStart = ConnectedInnerCorner,
        bottomStart = ConnectedInnerCorner,
        topEnd = outer,
        bottomEnd = outer,
    )
    val top: Shape = RoundedCornerShape(
        topStart = outer,
        topEnd = outer,
        bottomStart = ConnectedInnerCorner,
        bottomEnd = ConnectedInnerCorner,
    )
    val bottom: Shape = RoundedCornerShape(
        topStart = ConnectedInnerCorner,
        topEnd = ConnectedInnerCorner,
        bottomStart = outer,
        bottomEnd = outer,
    )

    /** Returns the vertical-group shape for item [index] inside a group of size [count]. */
    fun verticalItemShape(index: Int, count: Int): Shape = when {
        count <= 1 -> single
        index <= 0 -> top
        index >= count - 1 -> bottom
        else -> middle
    }

    /** Returns the horizontal-group shape for item [index] inside a segmented row of size [count]. */
    fun horizontalItemShape(index: Int, count: Int): Shape = when {
        count <= 1 -> single
        index <= 0 -> leading
        index >= count - 1 -> trailing
        else -> middle
    }

    companion object {
        fun of(outer: Dp = 20.dp): ConnectedShapes = ConnectedShapes(CornerSize(outer))
    }
}
