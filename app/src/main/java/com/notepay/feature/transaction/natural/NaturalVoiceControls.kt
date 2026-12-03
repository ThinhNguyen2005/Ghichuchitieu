package com.notepay.feature.transaction.natural

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.navigation.rememberNotePayReducedMotion
import com.notepay.core.platform.speech.VoiceInputError

@Composable
internal fun VoiceMicButton(
    isListening: Boolean,
    rmsNormalized: Float,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val reducedMotion = rememberNotePayReducedMotion()
    val targetScale = if (isListening && !reducedMotion) {
        1f + (rmsNormalized * 0.12f)
    } else {
        1f
    }
    val pulseScale by animateFloatAsState(
        targetValue = targetScale,
        label = "voiceMicPulse",
    )

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (isListening) AppTheme.colors.sand else AppTheme.colors.surfaceRaised,
        contentColor = if (isListening) AppTheme.colors.onSand else AppTheme.colors.textPrimary,
        border = BorderStroke(
            width = 0.5.dp,
            color = if (isListening) AppTheme.colors.sand else AppTheme.colors.hairline,
        ),
        modifier = Modifier
            .size(48.dp)
            .graphicsLayer {
                scaleX = pulseScale
                scaleY = pulseScale
            },
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isListening) Icons.Rounded.Stop else Icons.Rounded.Mic,
                contentDescription = stringResource(
                    if (isListening) {
                        R.string.natural_entry_voice_stop_cd
                    } else {
                        R.string.natural_entry_voice_start_cd
                    },
                ),
            )
        }
    }
}

@Composable
internal fun VoiceListeningIndicatorRow() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.GraphicEq,
            contentDescription = null,
            tint = AppTheme.colors.textSecondary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = stringResource(R.string.natural_entry_voice_listening),
            style = MaterialTheme.typography.labelMedium,
            color = AppTheme.colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun VoiceInputError.toStringRes(): Int = when (this) {
    VoiceInputError.PERMISSION_DENIED -> R.string.natural_entry_voice_permission_denied
    VoiceInputError.UNAVAILABLE -> R.string.natural_entry_voice_unavailable
    VoiceInputError.NO_MATCH -> R.string.natural_entry_voice_no_match
    VoiceInputError.NETWORK -> R.string.natural_entry_voice_network_error
    VoiceInputError.AUDIO,
    VoiceInputError.UNKNOWN,
    -> R.string.natural_entry_voice_error
}
