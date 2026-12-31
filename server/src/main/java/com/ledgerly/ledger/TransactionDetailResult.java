package com.ledgerly.ledger;

import java.time.Instant;
import java.util.List;

/**
 * Detailed ledger view of a single transaction including immutable journal entries (PRD Section 8).
 */
public record TransactionDetailResult(
    long transactionId,
    TransactionStatus status,
    Long reversesId,
    String currency,
    long amountMinor,
    long sourceAccountId,
    long destinationAccountId,
    String memo,
    String createdBy,
    Instant createdAt,
    List<JournalEntryResult> entries
) {
}
