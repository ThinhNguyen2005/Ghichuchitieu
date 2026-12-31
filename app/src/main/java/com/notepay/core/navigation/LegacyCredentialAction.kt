package com.notepay.core.navigation

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.notepay.data.backup.LegacyCredentialRequest
import com.notepay.data.backup.LegacyVaultAction

/** Ephemeral nonce; if recreated without it, ignore the result and ask again. */
@Composable
internal fun rememberLegacyCredentialAction(
    request: (LegacyVaultAction) -> LegacyCredentialRequest?,
    finish: (String, Int) -> Unit,
    unavailable: () -> Unit,
): (LegacyVaultAction) -> Unit {
    var pendingNonce by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val nonce = pendingNonce
        pendingNonce = null
        if (nonce != null) finish(nonce, result.resultCode)
    }
    return { action ->
        if (pendingNonce == null) {
            val confirmation = request(action)
            if (confirmation == null) {
                unavailable()
            } else {
                pendingNonce = confirmation.nonce
                try {
                    launcher.launch(confirmation.intent)
                } catch (_: Exception) {
                    pendingNonce = null
                    finish(confirmation.nonce, Activity.RESULT_CANCELED)
                    unavailable()
                }
            }
        }
    }
}
