package com.ledgerly.ledger;

/**
 * Command to reverse an existing posted transaction via a compensating reversal transaction.
 */
public record ReverseTransactionCommand(
    long transactionId,
    String actor,
    String memo,
    String requestId
) {
}
