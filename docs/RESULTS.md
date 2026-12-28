# Ledgerly Measured Results

All numbers below come directly from test output in this repository. No unmeasured numbers or estimates are included.

## Test Environment

- **Date:** 2026-12-28
- **Commit:** `51a4285` (before security / JWT changes)
- **Command:** `.\mvnw.cmd test` (in `server/`, active Spring profile `test`)
- **Machine:** Windows 11 (`Microsoft Windows NT 10.0.26300.0`, `amd64`), 8 logical processors (`AMD64 Family 23 Model 104 Stepping 1, AuthenticAMD`)
- **Runtime & Database:** Java `25.0.1+8-LTS-27`, Spring Boot `4.2.1`, Embedded Tomcat `11.0.30` (random local port, HTTP/2 `h2c` in test profile), local PostgreSQL `19.0` (`ledgerly_test`)
- **Connection Pool Size:** HikariCP `maximumPoolSize = 10` (`hikariPoolSize=10`)

## Suite Totals (`.\mvnw.cmd test`)

| Test Class | Tests Run | Failures | Errors | Skipped | Elapsed |
|---|---|---|---|---|---|
| `SchemaAndImmutabilityTest` | 6 | 0 | 0 | 0 | 3.912 s |
| `LedgerServiceTest` | 10 | 0 | 0 | 0 | 7.430 s |
| `LedgerHttpAndConcurrencyTest` | 6 | 0 | 0 | 0 | 34.83 s |
| `ReconciliationTest` | 4 | 0 | 0 | 0 | 7.907 s |
| **Total** | **26** | **0** | **0** | **0** | **1m 15s** |

## Measured Concurrency & Correctness Results

| Scenario | Test Method | Pool Size | Printed Result |
|---|---|---|---|
| 1,000 concurrent idempotent retries (same `Idempotency-Key`, same body) | `LedgerHttpAndConcurrencyTest#concurrentThousandRetriesCreateOneTransactionAndIdenticalResponses` | 10 | `threads=1000 hikariPoolSize=10 status201=1000 distinctResponses=1` (1 transaction, 2 journal entries, 1 audit row, 1 outbox event) |
| 50 concurrent transfers of `100` from a wallet holding `100` (distinct keys) | `LedgerHttpAndConcurrencyTest#concurrentFiftyTransfersFromWalletHolding100SucceedsExactlyOnce` | 10 | `threads=50 hikariPoolSize=10 succeeded201=1 rejected422=49` |
| 30 concurrent reversals of one posted transaction | `LedgerHttpAndConcurrencyTest#concurrentReversalsOfOneTransactionSucceedsExactlyOnce` | 10 | `threads=30 hikariPoolSize=10 succeeded201=1 conflict409=29` |
| 500 opposing transfers between two accounts (`A -> B` and `B -> A`) | `LedgerHttpAndConcurrencyTest#opposingTransfersBetweenTwoAccountsProduceZeroDeadlocks` | 10 | `threads=20 requests=500 hikariPoolSize=10 succeeded201=500 failed=0` |
| 360 random concurrent transfers across 6 wallets including funding deposits | `LedgerHttpAndConcurrencyTest#randomConcurrentTransfersIncludingDepositsPreserveAllInvariants` | 10 | `threads=24 requests=360 hikariPoolSize=10 posted201=349 insufficient422=11` (total debits == credits, sum of balances == 0, cached == recomputed) |
| 30 concurrent reconciliation snapshots during 300 active transfers | `ReconciliationTest#repeatedReconciliationRunsDuringConcurrentTransfersReportZeroFalseMismatches` | 10 | `transferThreads=12 reconThreads=2 hikariPoolSize=10 posted=300 rejected=0 cleanReconRuns=30 dirtyReconRuns=0` |

## Failure-Injection & Negative Verification (from the same run)

- **Deadlock proof (`LedgerHttpAndConcurrencyTest#opposingTransfersBetweenTwoAccountsProduceZeroDeadlocks`):** Temporarily removing `.sorted()` in `LedgerService.loadAndLockAccounts` caused the test to fail (`Tests run: 1, Failures: 0, Errors: 1, Skipped: 0`, `expected: 201 but was: 500` on PostgreSQL deadlock). Restoring `.sorted()` returned `succeeded201=500 failed=0`.
- **Reconciliation discrepancy injection (`ReconciliationTest#detectsEveryInjectedDiscrepancyWithoutAutoCorrectingAndRestores`):** Injected cached balance mismatch (`999` vs `500`), missing `account_balances` row, and unbalanced transaction (`500` DEBIT vs `300` CREDIT) were all detected without auto-correction (`clean=false`), and post-restore reconciliation returned `clean=true`.
- **Mid-transfer failure rollback (`LedgerServiceTest#forcedMidTransferFailureRollsBackAllStateAtomically`):** Forced exception in `OutboxService.enqueue` rolled back `transactions`, `journal_entries`, `account_balances`, `audit_log`, `idempotency_records`, and `outbox_events` atomically; retry with the same key succeeded.
