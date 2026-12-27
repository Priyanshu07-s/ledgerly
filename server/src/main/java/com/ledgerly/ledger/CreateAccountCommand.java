package com.ledgerly.ledger;

/**
 * Command to create a new non-system ledger account initialized to a zero balance.
 */
public record CreateAccountCommand(
    AccountType accountType,
    String currency,
    String ownerClientId,
    String actor,
    String requestId
) {
}
