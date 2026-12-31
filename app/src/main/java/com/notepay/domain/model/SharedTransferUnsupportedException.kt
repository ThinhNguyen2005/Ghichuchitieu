package com.notepay.domain.model

/** Shared transaction API does not atomically represent a pair or its transfer group. */
class SharedTransferUnsupportedException : IllegalStateException(
    "Transfers involving shared wallets are unavailable until atomic shared transfer support is implemented",
)
