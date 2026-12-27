package com.ledgerly.ledger;

import java.time.Instant;

/**
 * Account snapshot returned after creation or lookup.
 */
public record AccountResult(
    long id,
    AccountType accountType,
    String currency,
    String ownerClientId,
    AccountStatus status,
    boolean system,
    boolean allowNegative,
    long balanceMinor,
    Instant createdAt
) {
}
