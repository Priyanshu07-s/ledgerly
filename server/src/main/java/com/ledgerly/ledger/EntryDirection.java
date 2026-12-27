package com.ledgerly.ledger;

/**
 * Double-entry direction for a journal entry.
 */
public enum EntryDirection {
    DEBIT,
    CREDIT;

    public EntryDirection opposite() {
        return this == DEBIT ? CREDIT : DEBIT;
    }
}
