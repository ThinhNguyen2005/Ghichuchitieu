package com.notepay.core.designsystem.component.surface

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.NotePayTheme

@Preview(name = "Surface states light", widthDp = 360, showBackground = true)
@Preview(name = "Surface states dark", widthDp = 360, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun AppSurfaceStatesPreview() {
    NotePayTheme(reduceMotion = true) {
        val colors = AppTheme.colors
        val padding = PaddingValues(AppTheme.dimensions.spaceLarge)
        Column(
            modifier = Modifier.padding(AppTheme.dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(AppTheme.dimensions.spaceMedium),
        ) {
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = padding,
                onClick = {},
            ) {
                Text("Clickable")
            }
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = padding,
                onClick = {},
                enabled = false,
            ) {
                Text("Disabled")
            }
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth().semantics { selected = true },
                contentPadding = padding,
                border = chooseSurfaceOutline(semantic = BorderStroke(1.dp, colors.primary)),
                onClick = {},
            ) {
                Text("Selected")
            }
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = padding,
                border = chooseSurfaceOutline(semantic = BorderStroke(1.dp, colors.error)),
            ) {
                Text("Error")
            }
        }
    }
}
