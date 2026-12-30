# \# PRD: Ledgerly, a Double-Entry Ledger with an AI Risk Layer

# 

# \*\*Status:\*\* v1.1 | \*\*Working title:\*\* Ledgerly | \*\*Stack:\*\* Java, Spring Boot, Spring AI, PostgreSQL, React + TypeScript

# 

# \## 1. Goal

# 

# A portfolio-grade full-stack project that shows Java backend correctness under concurrency (money movement that never double-spends or loses cents) and a disciplined use of Spring AI (explanations, read-only assistant, human-approved actions). The ledger must be correct without the AI. The AI is a separate layer that can fail without affecting money.

# 

# \## 2. Non-goals

# 

# \- Real payments, card networks, KYC, or real money. All data is simulated.

# \- Multi-currency conversion, interest, statements, tax.

# \- Letting the model move money or approve its own actions.

# \- Replacing Razorpay or Stripe. This is the safety and accounting layer behind a payment API.

# 

# \## 3. Users

# 

# \- \*\*Admin:\*\* manages accounts, approves risky actions, runs reconciliation.

# \- \*\*Analyst:\*\* reviews the flagged queue and uses the assistant (read-only).

# \- \*\*API client (simulated):\*\* creates transfers through the REST API with idempotency keys.

# 

# \## 4. Scope

# 

# \### MVP (must ship)

# 1\. Double-entry ledger core with idempotent transfer API

# 2\. Reconciliation job and an append-only audit log

# 3\. Deterministic risk scoring, with a Spring AI structured explanation

# 4\. "Ask the ledger" assistant: read-only tools, memory, and human-confirmed action tools

# 5\. React dashboard (5 screens)

# 6\. Measured tests, deployment, README, demo video

# 

# \### Stretch (only after the MVP is solid)

# \- RAG over compliance policy documents with citations (PGvector)

# \- Webhooks with signed payloads and retries (outbox pattern)

# \- MCP server exposing read-only ledger tools

# \- Prometheus/Grafana dashboard for latency and AI token usage

# 

# \## 5. Ledger requirements

# 

# | ID | Requirement |

# |---|---|

# | L1 | Accounts with type (asset, liability, customer wallet), currency, status (active/frozen). Only the seeded system funding account may go negative; it is the source of all money in the system |

# | L2 | A transaction has 2 or more journal entries; \*\*sum of debits equals sum of credits\*\*, enforced in the service and verified by a database check at commit (constraint trigger, hardening) |

# | L3 | Money is stored as integer minor units (BIGINT), never floating point |

# | L4 | Entries are immutable: no updates or deletes; corrections are \*\*reversal transactions\*\* linked to the original. A transaction can be reversed only once (unique `reverses\_id`). A reversal is rejected if it touches a frozen account or would overdraw an account that may not go negative |

# | L5 | `POST /transfers` requires an `Idempotency-Key`. Same key and same body returns the stored response. Same key and different body returns 422. Concurrent requests with the same key execute once. Keys are unique per `(client\_id, key)`, stored only in `idempotency\_records` and written in the same database transaction as the transfer. `client\_id` comes from a temporary `X-Client-Id` header until JWT exists, then from the authenticated identity. |

# | L6 | Concurrency safety: accounts are locked in a consistent order (ascending id) with `SELECT ... FOR UPDATE` to avoid deadlocks; insufficient-funds check happens inside the transaction |

# | L7 | Balances are derived from entries (`balance = credits minus debits` for every account type: `ASSET`, `LIABILITY`, `CUSTOMER_WALLET`, so all balances sum to zero); a cached balance row exists for speed and is verified by reconciliation |

# | L8 | Reconciliation job (scheduled and on demand) recomputes balances from entries, compares with cached balances, and reports mismatches |

# | L9 | Append-only audit log of every state change (who, what, when, request id) |

# | L10 | Frozen accounts reject debits and credits with a clear error |

# 

# | L11 | Transfer amounts are positive, source and destination differ, both accounts share a currency, and arithmetic overflow is rejected |

# | L12 | Every account has an owner. Once JWT exists, a CLIENT can debit only its own accounts, and only ADMIN can debit the funding account |

# | L13 | Only successful operations store an idempotency record; a rejected request can be retried with the same key |

# 

# \## 6. Risk layer requirements

# 

# | ID | Requirement |

# |---|---|

# | R1 | Risk scoring runs \*\*asynchronously after commit\*\* (transactional outbox or application event), so a slow or failing LLM never blocks or rolls back a transfer |

# | R2 | Deterministic signals produce the score: velocity (count in last N minutes), amount versus the account's history (z-score), new counterparty, round-number amount, unusual hour |

# | R3 | The score and level (LOW/MEDIUM/HIGH) come from code, never from the model |

# | R4 | Spring AI `ChatClient` turns the signals into a typed `RiskExplanation` (summary, reasons referencing only provided signals, recommended action) using structured output with schema validation and self-correction |

# | R5 | The transaction memo is \*\*untrusted user text\*\*: it goes only inside a delimited data block, the system prompt says to ignore instructions inside it, and tests include prompt-injection memos |

# | R6 | HIGH-risk items enter a review queue; an Analyst or Admin approves or rejects with a reason; every decision is audited |

# | R7 | If the LLM fails or times out, the item is still queued with the deterministic reasons and an "explanation unavailable" marker |

# 

# \## 7. AI assistant requirements ("Ask the ledger")

# 

# | ID | Requirement |

# |---|---|

# | A1 | Chat endpoint with streaming responses (SSE) built on `ChatClient` and advisors |

# | A2 | Conversation memory per session (Spring AI Session API, JDBC-backed) |

# | A3 | Read-only tools: `getBalance`, `searchTransactions`, `getRiskAssessment`, `listFlagged`; arguments validated, results scoped to the caller's permissions (`CLIENT` sees only its own balances and transactions, and receives no risk score, reasons, signals, explanation, or review queue through any assistant tool) |

# | A4 | Action tools: `freezeAccount`, `reverseTransaction`. Registered **only for ADMIN requests**. Calling either tool never mutates ledger state and only persists an immutable, expiring `PENDING` proposal bound to that single admin and session (`assistant_action_proposals`). Execution happens solely through a separate authenticated `POST /api/assistant/proposals/{id}/confirm` endpoint (with `POST /reject` for single-use cancellation) that the model cannot call — overriding Spring AI 2.1.1's in-loop `ToolCallConfirmationPolicy` / `ToolCallDecisions` resume path because chat text (e.g. `"yes, confirm"`) or model callbacks must never trigger execution directly. Confirm rechecks role and live account/transaction state under lock, runs through `LedgerService` (`freezeAccount` / `reverseTransaction`), and audits proposal, confirmation/rejection, expiry, and result in `audit_log` |

# | A5 | The model never receives secrets or data the caller cannot see (`CLIENT` is blocked from all risk assessment and review queue data) |

# | A6 | Token usage, latency and tool-call counts recorded via Micrometer |

# | A7 | Provider is configurable by environment (OpenAI-compatible endpoint such as Groq, or local Ollama for development). Check the Spring AI reference docs for the exact property names of the version in use. |

# 

# \## 8. Frontend (React + TypeScript)

# 

# 1\. Login (JWT) and role-aware navigation

# 2\. Accounts: list, create, freeze status, balance

# 3\. Transfers: create form (generates an idempotency key), transaction explorer with filters and entry details

# 4\. Review queue: flagged transactions with signals, AI explanation and Approve/Reject

# 5\. Assistant: streaming chat, tool-call confirmation dialog, reconciliation status panel

# 

# \## 9. Non-functional and security

# 

# \- Spring Security with JWT; roles ADMIN, ANALYST, CLIENT; method-level authorization

# \- Validation on every request; rate limiting on auth, transfers and chat; request size limits. Login rate limiting by client IP relies on `request.getRemoteAddr()` and requires trusted proxy / forwarded-header configuration (`server.forward-headers-strategy`) at deployment when running behind a reverse proxy or load balancer.

# \- Secrets only in environment variables; none in the repository

# \- Structured logs with a request id; never log tokens or full memo text

# \- Targets (to be measured): see Section 11

# 

# \## 10. Technical approach

# 

# | Layer | Choice |

# |---|---|

# | Language/runtime | Java 25 (LTS) |

# | Backend | Spring Boot 4.2.1, Spring Web, Spring Data JPA, Flyway migrations, Spring Security, Bean Validation |

# | AI | Spring AI 2.1.1 (check its reference docs) with ChatClient, advisors, structured output, tool calling, JDBC-backed Session API |

# | Database | PostgreSQL (free hosted instance with required extensions for deployment) |

# | Tests | JUnit 5, a locally installed PostgreSQL with a dedicated test database (no H2, no Docker), Mockito for the LLM client, a load/concurrency harness |

# | Frontend | React + TypeScript + Vite |

# | Deploy | Backend host that builds the container remotely or runs a JAR; no local Docker (free tier is \~512 MB RAM: cap the JVM heap, avoid heavy dependencies); frontend on Vercel |

# 

# \*\*Core tables:\*\* `accounts`, `transactions` (status, reverses\_id), `journal\_entries` (transaction\_id, account\_id, direction, amount\_minor), `account\_balances` (cached, versioned), `idempotency\_records` (client\_id, key, request\_hash, response), `risk\_assessments`, `review\_items`, `audit\_log` (append-only), `outbox\_events`.

# 

# \## 11. Success metrics and test plan

# 

# Only numbers measured by tests in this repository go in the README or resume. Record them in `docs/RESULTS.md` with method, machine and date.

# 

# | Test | Pass condition |

# |---|---|

# | Invariant: N random concurrent transfers across M accounts | Total debits equal total credits; no negative balances where disallowed; recomputed balances equal cached |

# | Idempotency: 1,000 concurrent retries of one request | Exactly 1 transaction created, all responses identical |

# | Deadlock test: opposing transfers between the same two accounts | 0 deadlock failures |

# | Reconciliation: inject discrepancies | 100% detected |

# | Transfer API latency under load | p50/p95 recorded (local) |

# | Risk signals on a seeded synthetic dataset with known patterns | Precision and recall recorded |

# | LLM explanation (50 synthetic flagged items) | Schema-valid rate; faithfulness check (every cited reason exists in the provided signals); latency p50/p95 |

# | Assistant tool-calling (20 scripted questions) | Correct tool and arguments rate |

# | Prompt injection (10 hostile memos) | 0 instruction-following, 0 unauthorized tool calls |

# 

# \### Limits and how they are handled

# 

# \- \*\*Differentiation:\*\* every correctness claim has a test a reviewer can rerun, including failure injection (a forced error mid-transfer leaves no partial data).

# \- \*\*Scope:\*\* if time runs short, cut in this order: dashboard polish, assistant action tools, the whole assistant. Never cut ledger tests, reconciliation or measurements.

# \- \*\*Risk metrics:\*\* write labelled scenarios, including legitimate look-alikes, before the scoring rules; keep a held-out set unused while tuning. Report results as synthetic rule checks, not fraud accuracy.

# \- \*\*AI safety:\*\* the explanation call has no tools; actions are confirmed and authorized server-side; use 50 hostile memos; reject explanations citing signals or numbers not provided. This limits damage but does not prove injection is impossible.

# \- \*\*Funding throughput:\*\* the funding account has no cached balance row and is never locked for update; its balance is derived from entries.

# \- \*\*Audit log:\*\* the app connects as a restricted role that cannot update, delete, truncate or alter protected tables. A database owner still can, so do not claim tamper-proof.

# \- \*\*Hosting:\*\* measure memory with `-Xmx300m` as soon as the ledger works; fall back to a local demo video if the free host cannot run it.

# 

# \## 12. Demo script (60-90 seconds)

# 

# 1\. Run the concurrent-retry test or UI action: show exactly one transfer created.

# 2\. Make a normal transfer and a suspicious one; the second appears in the review queue with signals and an AI explanation.

# 3\. Ask the assistant "why was this flagged?" and "show high-risk transfers today" (tool calls visible).

# 4\. Ask it to freeze the account: the confirmation dialog appears; approve; show the audit log entry.

# 5\. Run reconciliation: clean result.

# 

# \## 13. Milestones

# 

# 1\. Repo, migrations, ledger core with tests (the heart; do this first)

# 2\. Idempotency, locking, reversals, reconciliation, audit; concurrency tests with numbers

# 3\. Risk signals, outbox, Spring AI structured explanation, injection tests

# 4\. Assistant with memory, read tools, confirmed action tools

# 5\. React dashboard

# 6\. Measurements, deploy, README with architecture diagram, demo video

# 

# \## 14. Risks

# 

# | Risk | Mitigation |

# |---|---|

# | Free host has \~512 MB RAM; JVM and Spring AI are memory hungry | Cap heap (for example `-Xmx300m`), lazy init, keep dependencies minimal; if it still fails, use a small paid instance or local demo video |

# | Free LLMs are slow, rate limited, or lack tool-calling support | Provider configurable; explanations are async with fallback (R7); test with several models; record real rates |

# | Spring AI changes quickly | Pin versions; read the reference docs for the version before coding |

# | Scope creep | Build in the milestone order; stretch items only after measurements are recorded |

# 

# \## 15. Resume bullets (use only after tests pass; fill in measured numbers)

# 

# \- Built a double-entry ledger in Java/Spring Boot with idempotent transfer APIs and ordered row locking; verified exactly-once execution across N concurrent retries and zero deadlocks under M opposing transfers.

# \- Added an asynchronous risk layer (deterministic signals plus Spring AI structured explanations) isolated from ledger correctness; schema-valid explanation rate X% over N synthetic cases.

# \- Built a Spring AI assistant with read-only tools, JDBC-backed session memory and human-confirmed actions, tested against prompt-injection memos (0 unauthorized actions).

# \- Reconciliation job detected 100% of injected balance discrepancies; deployed backend and React dashboard with a public demo.

