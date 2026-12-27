package com.ledgerly.ledger;

/**
 * Raised when an idempotency key is reused by the same client with a different request payload.
 */
public class IdempotencyConflictException extends LedgerException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
