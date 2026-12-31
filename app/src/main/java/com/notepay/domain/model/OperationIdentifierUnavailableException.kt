package com.notepay.domain.model

/**
 * The globally unique provider operation identifier cannot be reserved safely.
 * Deliberately carries no owner, row, wallet or collision detail.
 */
class OperationIdentifierUnavailableException : IllegalArgumentException("Operation identifier unavailable")
