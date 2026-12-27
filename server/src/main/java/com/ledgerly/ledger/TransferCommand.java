package com.ledgerly.ledger;

/**
 * Command to execute an idempotent double-entry transfer between two accounts.
 */
public record TransferCommand(
    String clientId,
    String idempotencyKey,
    long sourceAccountId,
    long destinationAccountId,
    long amountMinor,
    String memo,
    String requestId
) {
}
