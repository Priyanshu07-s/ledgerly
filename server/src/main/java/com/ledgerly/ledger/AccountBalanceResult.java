package com.ledgerly.ledger;

/**
 * Balance query result. For the system funding account, {@code cachedVersion} is null
 * because its balance is derived directly from journal entries.
 */
public record AccountBalanceResult(
    long accountId,
    String currency,
    AccountStatus status,
    boolean system,
    long balanceMinor,
    Long cachedVersion
) {
}
