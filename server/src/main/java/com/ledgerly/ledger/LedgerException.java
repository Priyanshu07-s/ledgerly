package com.ledgerly.ledger;

/**
 * Base runtime exception for ledger domain and persistence rule violations.
 */
public abstract class LedgerException extends RuntimeException {

    protected LedgerException(String message) {
        super(message);
    }

    protected LedgerException(String message, Throwable cause) {
        super(message, cause);
    }
}
