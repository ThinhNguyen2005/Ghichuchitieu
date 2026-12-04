package com.notepay.data.backup

import android.content.Context
import com.notepay.data.datastore.AutoCaptureSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Full flavor implementation of [AutoCaptureBackupBridge].
 * Shares the file-level DataStore delegate via [AutoCaptureSettingsStore].
 */
@Singleton
open class AutoCaptureBackupBridge @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val store by lazy { AutoCaptureSettingsStore(context) }

    open suspend fun read(): AutoCaptureBackupData? {
        val current = store.settings.first()
        return AutoCaptureBackupData(
            autoCaptureEnabled = current.autoCaptureEnabled,
            enabledPackages = current.enabledPackages,
        )
    }

    open suspend fun restore(enabled: Boolean?, enabledPackages: Set<String>?) {
        store.restoreSettings(enabled = enabled, enabledPackages = enabledPackages)
    }
}
