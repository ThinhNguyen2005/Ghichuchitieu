package com.notepay.domain.model

/** Reconciliation is immutable until an explicit reversal workflow is available. */
class ReconciledTransactionException : IllegalStateException("Transaction is linked to a bill reconciliation")
