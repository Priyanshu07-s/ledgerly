package com.ledgerly.ledger;

/**
 * Raised when attempting to reverse a transaction that has already been reversed.
 */
public class AlreadyReversedException extends LedgerException {

    public AlreadyReversedException(long transactionId) {
        super("Transaction " + transactionId + " has already been reversed");
    }
}
