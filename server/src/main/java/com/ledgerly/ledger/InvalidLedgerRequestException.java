package com.ledgerly.ledger;

/**
 * Raised when a ledger command violates structural or business input rules.
 */
public class InvalidLedgerRequestException extends LedgerException {

    public InvalidLedgerRequestException(String message) {
        super(message);
    }
}
