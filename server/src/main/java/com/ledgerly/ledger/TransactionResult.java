package com.ledgerly.ledger;

import java.time.Instant;
import java.util.List;

/**
 * Posted or reversal transaction with its balanced journal entries.
 */
public record TransactionResult(
    long id,
    TransactionStatus status,
    Long reversesTransactionId,
    String memo,
    String createdBy,
    Instant createdAt,
    List<JournalEntryResult> entries
) {
    public TransactionResult {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }
}
