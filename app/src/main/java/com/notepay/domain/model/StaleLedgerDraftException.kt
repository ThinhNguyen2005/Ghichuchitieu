package com.notepay.domain.model

/** A saved draft belongs to another ledger incarnation or a pending restore. */
class StaleLedgerDraftException : IllegalStateException("Ledger changed; reopen draft")
