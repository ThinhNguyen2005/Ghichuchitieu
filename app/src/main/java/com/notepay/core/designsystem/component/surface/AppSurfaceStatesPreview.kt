package com.notepay.core.designsystem.component.surface

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.NotePayTheme

@Preview(name = "Surface states light", widthDp = 360, showBackground = true)
@Preview(name = "Surface states dark", widthDp = 360, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun AppSurfaceStatesPreview() {
    NotePayTheme(reduceMotion = true) {
        val colors = AppTheme.colors
        val dimensions = AppTheme.dimensions
        val padding = PaddingValues(dimensions.spaceLarge)
        val errorMessage = stringResource(R.string.error_record_transaction)
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceMedium),
        ) {
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = padding,
                onClick = {},
            ) {
                Text(stringResource(R.string.action_view_transaction))
            }
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = padding,
                onClick = {},
                enabled = false,
            ) {
                Text(stringResource(R.string.action_save))
            }
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth().semantics { selected = true },
                contentPadding = padding,
                border = chooseSurfaceOutline(semantic = BorderStroke(1.dp, colors.textSecondary)),
                onClick = {},
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier
                            .background(colors.sand, AppTheme.shapes.circle)
                            .padding(dimensions.spaceExtraSmall),
                        tint = colors.onSand,
                    )
                    Text(stringResource(R.string.billsplit_selected))
                }
            }
            AppSurfaceCard(
                modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { error(errorMessage) },
                contentPadding = padding,
                border = chooseSurfaceOutline(semantic = BorderStroke(1.dp, colors.error)),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = colors.error)
                    Text(errorMessage)
                }
            }
        }
    }
}
