package com.notepay.data.backup

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Play flavor no-op implementation of [AutoCaptureBackupBridge] matching the full flavor API.
 */
@Singleton
open class AutoCaptureBackupBridge @Inject constructor(
    @Suppress("UnusedPrivateProperty")
    @param:ApplicationContext private val context: Context,
) {
    open suspend fun read(): AutoCaptureBackupData? = null

    open suspend fun restore(enabled: Boolean?, enabledPackages: Set<String>?) = Unit
}
