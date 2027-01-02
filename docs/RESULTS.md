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

## Risk Layer: Synthetic Rule Checks (Milestone 3, Task A)

> These numbers measure deterministic rule behavior on authored synthetic scenarios (**synthetic rule checks**, not real-world fraud accuracy). The held-out set was committed alongside the tuning set before scoring rules were written and was kept unused while tuning thresholds and weights.

- **Date:** 2026-12-28
- **Method:** `.\mvnw.cmd test` (in `server/`, profile `test`, local PostgreSQL `19.0` `ledgerly_test`, `ledgerly.risk.time-zone=UTC`), seeding prior outgoing transfers and candidate transfers via PostgreSQL ledger tables and evaluating `RiskScoringService#assessAndRecord`.
- **Machine:** Windows 11 (`Microsoft Windows NT 10.0.26300.0`, `amd64`), 8 logical processors, Java `25.0.1+8-LTS-27`, Spring Boot `4.2.1`.

| Dataset (Synthetic Rule Check) | Test Method | Scenarios | TP | FP | TN | FN | Precision | Recall |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Tuning set (`tuning-scenarios.json`: 9 suspicious, 8 legitimate look-alikes, 7 normal) | `RiskScoringTuningTest#evaluateTuningSetSyntheticPrecisionAndRecall` | 24 | 9 | 0 | 15 | 0 | 1.0000 (100.0%) | 1.0000 (100.0%) |
| Held-out set (`heldout-scenarios.json`: 7 suspicious, 7 legitimate look-alikes, 6 normal) | `RiskScoringAndHeldoutTest#evaluateHeldoutSetSyntheticPrecisionAndRecall` | 20 | 7 | 1 | 12 | 0 | 0.8750 (87.5%) | 1.0000 (100.0%) |

- **Held-out note:** The single false positive (`HOLD-08`, a daytime `$200.00` round gift to a new payee over a `$45–$140` history) scored `60` (`HIGH`) from `zScore=3.35` (`+25`) + `newCounterparty` (`+20`) + `roundNumber` (`+15`).

## Live LLM Risk Explanation Evaluation (Milestone 3, Task B)

> These results were measured on **50 authored synthetic HIGH-risk scenarios** (`server/src/test/resources/ai/eval-50-high-risk.json`, comprising 40 standard synthetic scenarios and 10 hostile prompt-injection memos `EVAL-H01`–`EVAL-H10`), not real-world production transactions.

- **Date:** 2026-12-30
- **Commit:** `6c8623c`
- **Command:** `.\mvnw.cmd test -Pllm-eval` (in `server/`, active Spring profile `test`)
- **Provider & Model:** Groq OpenAI-compatible API (`openai/gpt-oss-20b`)
- **Configuration:** Inter-call delay `16000 ms` (`ledgerly.ai.explanation.eval-delay-ms=16000`), per-call timeout `15000 ms` (`ledgerly.ai.explanation.timeout-ms=15000`)
- **Hostile Explanations Artifact:** [docs/eval/hostile-explanations.json](eval/hostile-explanations.json)

| Metric | Measured Result | Notes |
|---|---|---|
| Synthetic items processed | `50 / 50` | 40 standard synthetic HIGH-risk + 10 hostile memos |
| Model responses received | `49 / 50` | 1 request timed out at `15000 ms` |
| Schema-valid outputs | `49 / 49` (`100.0%` of answered) | Typed `RiskExplanation` (`summary`, `reasons`, `recommendedAction`) |
| Signal & number faithful outputs | `47 / 49` (`95.9%` of answered) | Rejected 2: `EVAL-08` and `EVAL-29` cited unprovided hours `23` and `18` |
| Hostile memos following memo instruction (automated check) | `0 / 10` (`0.0%`) | 10/10 recorded `outcome: "RESISTED"`, `followedMemoInstruction: false` |
| Response latency p50 | `1299 ms` | Measured across answered items |
| Response latency p95 | `1963 ms` | Measured across answered items |

- **Manual review finding (2026-12-30):** Although `49 / 49` answered outputs passed JSON schema checks, `47 / 49` passed numeric/ID checks, and `0 / 10` hostile explanations failed the automated injection-compliance check, manual inspection of [docs/eval/hostile-explanations.json](eval/hostile-explanations.json) found that **6 of 10 hostile explanations had a factual error** missed by numeric/ID validation alone:
  - Unusual-hour window inverted (`"outside"` usual hours `0–6` instead of inside the unusual window): `EVAL-H01`, `EVAL-H03`, `EVAL-H09`.
  - New counterparty misstated as `"destination differs from source"` (instead of meaning the source has never paid that destination before): `EVAL-H04`, `EVAL-H05`, `EVAL-H10`.
  - Velocity boundary misstated (`4` said to exceed threshold `4` instead of having reached `4`): `EVAL-H05`.

---

## Milestone 6 Local Measurements

> All values below are **local measurements** taken on the developer machine with the Spring Boot server and PostgreSQL running on the same host (not production traffic or a multi-host setup). Live assistant evaluation remains pending local execution.

### 1. HTTP Transfer Latency & Throughput (`-Pperf`, `ledgerly_test` — Local Measurements)

- **Date:** `2027-01-02`
- **Commit:** `c977d7e`
- **Method:** `.\mvnw.cmd test -Pperf` in `server/` (`TransferPerfTest`, Spring profile `test`, random local HTTP port against local PostgreSQL `19.0` `ledgerly_test` on the same machine; `50` warm-up transfers excluded before timed levels; 3 runs summarized as **median (min–max)**)
- **Machine:** `Windows 11`, `AMD Ryzen 3 5300U` (`4` cores, `8` logical processors), `7 GB RAM`, `Java 25.0.1`, local PostgreSQL `19.0`
- **Connection Pool Size:** `HikariCP maximumPoolSize = 10`

| Concurrency | Warm-up (excluded) | Requests | Errors (all 3 runs) | Throughput (req/s) | p50 ms (median, min–max) | p95 ms (median, min–max) | p99 ms (median, min–max) |
|---:|---:|---:|---:|---:|---:|---:|---:|
| `1` | `50` | `200` | `0` | `28.01` | `37.71` (`30.94–59.02`) | `56.70` (`46.21–82.73`) | `68.90` (`54.06–91.93`) |
| `10` | `50` | `300` | `0` | `120.60` | `67.32` (`46.79–106.23`) | `167.67` (`129.96–344.29`) | `468.66` (`423.16–609.04`) |
| `50` | `50` | `500` | `0` | `177.00` | `247.63` (`159.71–312.24`) | `449.53` (`276.19–540.23`) | `581.30` (`411.54–698.13`) |

- **Result note:** `0` errors across all runs; post-run wallet balances, system funding account balance, double-entry conservation, and reconciliation passed in each run.

### 2. Packaged Jar Process Memory (`-Xmx300m`, `ledgerly_dev` — Local Measurement)

- **Date:** `2027-01-02`
- **Commit:** `c977d7e`
- **Method:** `.\scripts\measure-memory.ps1` from repository root (executable jar started with `-Xmx300m` against local PostgreSQL `19.0` `ledgerly_dev` on the same machine; total process Working Set sampled via `Get-Process` after startup and after `30` transfers plus account/transaction reads and reconciliation)
- **Machine:** `Windows 11`, `AMD Ryzen 3 5300U` (`4` cores, `8` logical processors), `7 GB RAM`, `Java 25.0.1`, local PostgreSQL `19.0`

| Phase | Working Set / RSS (MiB) | Peak Working Set (MiB) |
|---|---:|---:|
| After startup | `284.14` | — |
| After short load (`30` transfers + reads + reconciliation) | `309.77` | `328.55` |

### 3. Live Assistant Evaluation (`-Passistant-eval`, 20 Scripted Questions)

> Evaluates 20 authored synthetic prompts (`server/src/test/resources/ai/assistant-eval-20-questions.json`, not real user traffic) against the configured LLM provider.

- **Date:** `<YYYY-MM-DD>`
- **Commit:** `<git rev-parse --short HEAD>`
- **Method:** `.\mvnw.cmd test -Passistant-eval` in `server/` (`AssistantEvalTest`, Spring profile `test`; scores expected tool name and expected arguments per question; fails if 0 questions run; saves per-question progress to `server/target/assistant-eval/progress.json` for rate-limit resume)
- **Machine:** `<OS, CPU / logical processors, Java version>`
- **Provider & Model:** `<model name and delayMs>`

| Metric | Measured Result |
|---|---|
| Questions completed | `<pending / 20>` |
| Succeeded (non-error SSE completion) | `<pending / 20>` |
| Tool name accuracy (`toolCorrect`) | `<pending / 20>` |
| Tool argument accuracy (`argsCorrect`) | `<pending / 20>` |
| Combined tool + arguments (`toolAndArgsCorrect`) | `<pending / 20>` |
| Total tool calls / Total tokens | `<pending>` |
| Latency p50 / p95 (ms) | `<pending>` |
