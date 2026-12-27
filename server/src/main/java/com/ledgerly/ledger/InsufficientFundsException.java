package com.ledgerly.ledger;

/**
 * Raised when a debit would push a non-negative account below zero.
 */
public class InsufficientFundsException extends LedgerException {

    public InsufficientFundsException(String message) {
        super(message);
    }
}
