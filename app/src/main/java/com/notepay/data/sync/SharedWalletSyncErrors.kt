package com.notepay.data.sync

import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import io.github.jan.supabase.exceptions.RestException

internal fun normalizeSharedWalletSyncError(error: Throwable): Throwable =
    when ((error as? RestException)?.statusCode) {
        401 -> SharedWalletSessionRequiredException()
        403 -> SharedWalletPermissionDeniedException()
        else -> error
    }
