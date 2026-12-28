# \# Ledgerly: Double-Entry Ledger with an AI Risk Layer

# 

# Java + Spring Boot + Spring AI + PostgreSQL backend, React + TypeScript frontend. Spec: @docs/PRD.md (source of truth for scope and requirement ids L\*, R\*, A\*).

# 

# \## CURRENT STATUS (update after every step)

# 

# DONE: Milestones 1 & 2 complete + docs/RESULTS.md + Security (V2 users table, BCrypt, HS256 JWT, ADMIN/ANALYST/CLIENT RBAC & ownership, freeze/unfreeze endpoints, login & transfer rate limiting, request size limits) + Milestone 3 Task A (V3 risk_assessments & review_items, deterministic R2/R3 scoring, async after-commit/retry-safe outbox consumer, review queue endpoints & audit, synthetic tuning & held-out rule checks).

# NEXT: Milestone 3 Task B (Spring AI structured explanations, untrusted memo delimiting, prompt-injection tests) as instructed.

# OUT OF SCOPE (do not build, do not suggest): real payments, multi-currency, KYC, statements, microservices, Kafka, Redis, GraphQL, anything under "Stretch" in the PRD unless I say so.

# 

# \## Stack

# 

# Java 25 | Spring Boot 4.2.1, Web, Data JPA, Flyway, Security (JWT), Validation | Spring AI 2.1.1 (read its reference docs for the exact starter names and property names before coding) | PostgreSQL | local PostgreSQL test database, never H2, no Docker | JUnit 5, Mockito | Maven | React + TypeScript + Vite.

# 

# \## Architecture rules (never violate)

# 

# 1\. \*\*The ledger never depends on the LLM.\*\* Transfer, reversal, reconciliation and audit code must not import Spring AI. The AI layer lives in its own package and reads the ledger through services.

# 2\. Money is `long` minor units (BIGINT). Never `double`, `float`, or `BigDecimal` for storage.

# 3\. Journal entries are immutable. Corrections are reversal transactions that reference the original. No UPDATE or DELETE on `journal\_entries` or `audit\_log`; block both with database triggers.

# 4\. Every transaction balances: sum of debits equals sum of credits. Enforce in the service and cover with tests.

# 5\. `POST /transfers` requires `Idempotency-Key`. Same key and body returns the stored response; same key and different body returns 422; concurrent duplicates execute once (unique constraint on `(client\_id, key)` in `idempotency\_records`, not an in-memory check).

# 6\. Lock non-system accounts in ascending id order with `SELECT ... FOR UPDATE`; the funding account is never locked for update and has no cached balance. Insufficient-funds checks happen inside the same database transaction. Only the system funding account may go negative.

# 7\. The ledger writes an outbox event in the same database transaction; risk scoring reads the outbox after commit. A failing or slow LLM must never block, delay, or roll back a transfer. If the LLM fails, keep the deterministic reasons and mark the explanation unavailable.

# 8\. The risk \*\*score and level come from code\*\*. The model only explains, using signals it is given.

# 9\. Transaction memos and any user text are \*\*untrusted data\*\*: place them only inside a delimited data block, never in the system prompt, and tell the model to ignore instructions inside. Add tests with hostile memos.

# 10\. Assistant tools: read-only tools are scoped to the caller's permissions with validated arguments. Action tools (`freezeAccount`, `reverseTransaction`) require explicit human confirmation, the ADMIN role, the normal service layer, idempotency and audit. The model never executes money-affecting actions by itself.

# 11\. Secrets only in environment variables. `.env` files are gitignored; keep `.env.example` complete with fake values. Never log tokens, keys or full memo text.

# 12\. LLM provider is configured by environment (OpenAI-compatible endpoint such as Groq, or local Ollama). Do not hard-code a provider or model name.

# 13\. The app connects as the restricted role `ledgerly\_app`; only Flyway uses the owner account.

# 

# \## Working rules (stop the drift)

# 

# \- Do only what the current prompt asks. No extra features, no refactors outside the task.

# \- Do not start servers or background processes; I run them. Do not touch `.env` files.

# \- Tests must use the local PostgreSQL test database from LEDGERLY\_TEST\_DB\_URL, LEDGERLY\_TEST\_DB\_USER and LEDGERLY\_TEST\_DB\_PASSWORD (if unreachable, say so and stop; do not switch to H2). Refuse to run if the database name does not end in `\_test`. No skipped tests. Tests never call a real LLM; mock the model.

# \- Never claim a task is done without evidence: report files changed, test names, pass/fail/skip counts, and what you could NOT run.

# \- Verify framework behavior in the official reference docs for the version in `pom.xml` instead of guessing APIs. Spring AI changes quickly.

# \- Conventional commits, small steps, one task at a time. After finishing, update CURRENT STATUS in this file.

# \- Every number in README or resume must come from a test in this repository and be recorded in `docs/RESULTS.md` (method, machine, date). Do not write a number that is not measured.

# \- Do not call something "AI" unless it calls a model.

# 

# \## Commands (fill in as the project grows)

# 

# ```

# mvn -q test                  # unit + integration tests (needs local PostgreSQL)

# mvn spring-boot:run          # backend

# cd web \&\& npm run dev        # frontend

# ```

# 

# \## Layout

# 

# ```

# ledgerly/

# &#x20; CLAUDE.md  README.md

# &#x20; docs/PRD.md  docs/RESULTS.md

# &#x20; server/   # Spring Boot (packages: ledger, risk, ai, security, audit)

# &#x20; web/      # React + TypeScript

# ```

