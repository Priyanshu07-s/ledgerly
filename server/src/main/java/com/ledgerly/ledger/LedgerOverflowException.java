package com.ledgerly.ledger;

/**
 * Raised when minor-unit integer arithmetic would overflow 64-bit signed limits.
 */
public class LedgerOverflowException extends LedgerException {

    public LedgerOverflowException(String message) {
        super(message);
    }

    public LedgerOverflowException(String message, Throwable cause) {
        super(message, cause);
    }
}
