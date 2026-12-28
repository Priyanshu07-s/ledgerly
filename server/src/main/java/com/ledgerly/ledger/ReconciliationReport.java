package com.ledgerly.ledger;

import java.time.Instant;
import java.util.List;

/**
 * Snapshot report produced by ledger reconciliation (PRD L8).
 * Report-only: reconciliation never mutates balances or transactions.
 */
public record ReconciliationReport(
    boolean clean,
    int accountsChecked,
    int transactionsChecked,
    long systemFundingBalanceMinor,
    long totalLedgerBalanceMinor,
    List<BalanceMismatch> balanceMismatches,
    List<MissingBalanceRow> missingBalanceRows,
    List<UnbalancedTransaction> unbalancedTransactions,
    Instant ranAt
) {
    public ReconciliationReport {
        balanceMismatches = balanceMismatches == null ? List.of() : List.copyOf(balanceMismatches);
        missingBalanceRows = missingBalanceRows == null ? List.of() : List.copyOf(missingBalanceRows);
        unbalancedTransactions = unbalancedTransactions == null ? List.of() : List.copyOf(unbalancedTransactions);
    }

    public record BalanceMismatch(
        long accountId,
        String currency,
        long cachedBalanceMinor,
        long recomputedBalanceMinor
    ) {
    }

    public record MissingBalanceRow(
        long accountId,
        String currency,
        long recomputedBalanceMinor
    ) {
    }

    public record UnbalancedTransaction(
        long transactionId,
        long entryCount,
        long debitTotalMinor,
        long creditTotalMinor
    ) {
    }
}
