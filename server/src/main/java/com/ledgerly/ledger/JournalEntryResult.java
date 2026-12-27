package com.ledgerly.ledger;

/**
 * Immutable journal entry line item belonging to a posted or reversal transaction.
 */
public record JournalEntryResult(
    long id,
    long accountId,
    EntryDirection direction,
    long amountMinor
) {
}
