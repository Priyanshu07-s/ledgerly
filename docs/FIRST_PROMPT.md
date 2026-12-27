Project: Ledgerly. Read CLAUDE.md and docs/PRD.md fully; they are the rules and the spec. Don't start servers, don't touch .env files, don't add anything outside this task.

Task: PRD milestones 1 and 2, except reconciliation. NO Spring AI yet. Work in the three steps below, in order. After each step run the tests, commit (conventional commits), report, and STOP until I say "continue".

Setup facts: Windows, Java 25, local PostgreSQL, no Docker. Tests read LEDGERLY_TEST_DB_URL, LEDGERLY_TEST_DB_USER and LEDGERLY_TEST_DB_PASSWORD (owner, used only by Flyway and test setup) and LEDGERLY_TEST_APP_DB_PASSWORD (role ledgerly_app, used by the application code under test). The role already exists.

STEP 1: project and schema
- Maven project in server/ with the Maven wrapper (if you cannot add it, tell me): Java 25, Spring Boot 4.2.1, Web, Data JPA, Validation, Flyway, PostgreSQL driver, JUnit 5. Verify starter names against the reference docs. Packages: ledger, audit, risk, ai, security (only ledger and audit get code now).
- Flyway V1: accounts (currency, owner_client_id, status, system flag, allow_negative), transactions (status, reverses_id UNIQUE), journal_entries (BIGINT amount_minor > 0, direction), account_balances (cached, version), idempotency_records (client_id, key, request_hash, response; UNIQUE (client_id, key)), audit_log, outbox_events. Seed one funding account (system, allow_negative, owner "system", one stated currency, fixed documented id, no balance row).
- Triggers reject UPDATE, DELETE and TRUNCATE on journal_entries and audit_log. Grant ledgerly_app only what it needs; on those two tables only SELECT and INSERT.
- Tests run only if the database name ends in _test, and reset it with Flyway clean and migrate (clean enabled in the test profile only).
- Tests: schema migrates; the app role cannot update, delete, truncate or disable triggers on protected tables; the owner's UPDATE, DELETE and TRUNCATE are rejected by the triggers.

STEP 2: services
- Create account, transfer, reversal, balance query.
- Transfer: two entries, debits equal credits; reject non-positive amounts, same source and destination, currency mismatch, overflow, frozen accounts and insufficient funds. Lock only non-system accounts, ascending id. Funding balance is derived from entries.
- Reversal: a new transaction referencing the original, only once, rejected if an account is frozen or would be overdrawn.
- Idempotency: claim the key first (INSERT ... ON CONFLICT DO NOTHING) so a concurrent duplicate waits, then returns the stored response. Same key with a different body is an error. A rejected request stores nothing.
- Change, audit log, idempotency record and outbox event commit in one database transaction.
- Tests: each rule above, plus a forced failure mid-transfer that leaves no transaction, entry, balance change, audit row, idempotency record or outbox event.

STEP 3: REST and concurrency
- POST /api/accounts, POST /api/transfers, POST /api/transactions/{id}/reverse, GET /api/accounts/{id}/balance. Idempotency-Key and a temporary X-Client-Id header required on transfers; X-Client-Id becomes the owner of created accounts. Same key with a different body returns 422. Global exception handler. No authentication yet, local use only.
- Tests: random concurrent transfers including deposits (debits equal credits, all balances sum to zero, only the funding account negative, cached equals recomputed); 1,000 concurrent retries create one transaction with identical responses; opposing transfers between two accounts give 0 deadlocks.
- Tests print their counts. Do not write numbers into docs yet.

Each report: files created, test names with pass/fail/skip counts, anything you could not run, and what is NOT done. Update CURRENT STATUS in CLAUDE.md.