package com.ledgerly.ledger;

/**
 * Raised when an operation attempts to debit or credit a frozen account.
 */
public class AccountFrozenException extends LedgerException {

    public AccountFrozenException(long accountId) {
        super("Account " + accountId + " is FROZEN");
    }
}
