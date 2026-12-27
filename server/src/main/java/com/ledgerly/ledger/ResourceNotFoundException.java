package com.ledgerly.ledger;

/**
 * Raised when a requested ledger account or transaction does not exist.
 */
public class ResourceNotFoundException extends LedgerException {

    public ResourceNotFoundException(String message) {
        super(message);
    }
}
