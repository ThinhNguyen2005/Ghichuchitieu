package com.notepay.data.backup

import com.notepay.data.local.entity.LedgerControlEntity

internal fun LedgerControlEntity.isIdleRestoreMarker(): Boolean =
    phase == RestorePhase.IDLE.name && restoreId == null && settingsPayload == null

internal fun LedgerControlEntity?.requireKnownRestoreControl(): LedgerControlEntity =
    this?.takeIf { it.epoch.isNotBlank() }
        ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)

internal fun LedgerControlEntity.requireRestorePhase(): RestorePhase =
    RestorePhase.entries.firstOrNull { it.name == phase }
        ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)

internal fun LedgerControlEntity.hasConsistentRestoreMarker(restorePhase: RestorePhase): Boolean =
    if (restorePhase == RestorePhase.IDLE) isIdleRestoreMarker()
    else !restoreId.isNullOrBlank() && !settingsPayload.isNullOrBlank()
