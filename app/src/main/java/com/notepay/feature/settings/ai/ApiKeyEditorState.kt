package com.notepay.feature.settings.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * Secret editing state belongs to the visible sheet only, never a saved-state Bundle.
 * Null means no local edit yet; an explicit empty edit must not resurrect the saved key.
 */
@Stable
internal class ApiKeyEditorState {
    private var editedInput by mutableStateOf<String?>(null)
    var isVisible by mutableStateOf(false)
        private set

    fun input(savedKey: String?): String = editedInput ?: savedKey.orEmpty()

    fun edit(value: String) {
        editedInput = value
    }

    fun toggleVisibility() {
        isVisible = !isVisible
    }
}

@Composable
internal fun rememberApiKeyEditorState(): ApiKeyEditorState = remember { ApiKeyEditorState() }
