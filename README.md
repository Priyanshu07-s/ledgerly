# Ledgerly

Double-entry ledger backend with an asynchronous deterministic risk layer, human-confirmed AI risk explanations, and an Ask-the-Ledger Spring AI assistant.

- Product & API specification: [docs/PRD.md](docs/PRD.md)
- Measured benchmarks & evaluation results: [docs/RESULTS.md](docs/RESULTS.md)

## Prerequisites

- Java 25 (JDK 25)
- PostgreSQL 15+ (running locally)
- Maven Wrapper (`.\mvnw.cmd` on Windows, `./mvnw` on macOS/Linux)

## Local Development Database Setup

> **Important:** Always run the application against a dedicated **`ledgerly_dev`** database.
> **Never** point the running server at `ledgerly_test` — the integration test suite runs Flyway `clean` + `migrate` on any `*_test` database and wipes all tables at test context startup.

1. Connect to PostgreSQL as the superuser (`postgres`) and create the restricted application role plus a dedicated `ledgerly_dev` database:

```sql
CREATE ROLE ledgerly_app WITH LOGIN PASSWORD 'change_me_dev_app_password';
CREATE DATABASE ledgerly_dev;
\c ledgerly_dev
GRANT USAGE ON SCHEMA public TO ledgerly_app;
```

Flyway runs using the schema owner (`LEDGERLY_DB_USER` / `LEDGERLY_DB_PASSWORD`) and applies migrations (`V1` through `V8`) that grant least-privilege permissions on all tables and sequences to `ledgerly_app`.

## Environment Variables

Configure required environment variables using **non-production fake values** for local development (never commit real secrets or `.env` files; see [.env.example](.env.example)):

### PowerShell (Windows)

```powershell
$env:LEDGERLY_DB_URL="jdbc:postgresql://localhost:5432/ledgerly_dev"
$env:LEDGERLY_APP_DB_USER="ledgerly_app"
$env:LEDGERLY_APP_DB_PASSWORD="change_me_dev_app_password"
$env:LEDGERLY_DB_USER="postgres"
$env:LEDGERLY_DB_PASSWORD="change_me_dev_owner_password"

# JWT signing key (HMAC-SHA256, >= 32 bytes)
$env:LEDGERLY_JWT_SECRET="change_me_jwt_signing_secret_at_least_32_bytes_long"
$env:LEDGERLY_JWT_EXPIRATION_SECONDS="3600"

# Seeded startup accounts (hashed with BCrypt on boot)
$env:LEDGERLY_SEED_ADMIN_PASSWORD="change_me_admin_password"
$env:LEDGERLY_SEED_ANALYST_PASSWORD="change_me_analyst_password"
$env:LEDGERLY_SEED_CLIENT_PASSWORD="change_me_client_password"

# Optional OpenAI-compatible LLM provider (include /v1 for Spring AI 2.1.1)
$env:LEDGERLY_LLM_BASE_URL="https://api.groq.com/openai/v1"
$env:LEDGERLY_LLM_API_KEY="change_me_llm_api_key"
$env:LEDGERLY_LLM_MODEL="llama-3.3-70b-versatile"
```

### Bash (macOS / Linux)

```bash
export LEDGERLY_DB_URL="jdbc:postgresql://localhost:5432/ledgerly_dev"
export LEDGERLY_APP_DB_USER="ledgerly_app"
export LEDGERLY_APP_DB_PASSWORD="change_me_dev_app_password"
export LEDGERLY_DB_USER="postgres"
export LEDGERLY_DB_PASSWORD="change_me_dev_owner_password"

export LEDGERLY_JWT_SECRET="change_me_jwt_signing_secret_at_least_32_bytes_long"
export LEDGERLY_JWT_EXPIRATION_SECONDS="3600"

export LEDGERLY_SEED_ADMIN_PASSWORD="change_me_admin_password"
export LEDGERLY_SEED_ANALYST_PASSWORD="change_me_analyst_password"
export LEDGERLY_SEED_CLIENT_PASSWORD="change_me_client_password"

# Optional LLM settings
export LEDGERLY_LLM_BASE_URL="https://api.groq.com/openai/v1"
export LEDGERLY_LLM_API_KEY="change_me_llm_api_key"
export LEDGERLY_LLM_MODEL="llama-3.3-70b-versatile"
```

> Note: When `LEDGERLY_LLM_*` variables are left unset, the application still starts normally; HIGH-risk explanations fall back safely to `UNAVAILABLE` with deterministic reasons preserved.

## Start the Backend Server

From `server/`:

```powershell
cd server
.\mvnw.cmd spring-boot:run
```

On macOS/Linux:

```bash
cd server
./mvnw spring-boot:run
```

Default seeded logins (passwords match `LEDGERLY_SEED_*_PASSWORD`):
- `admin` (`ADMIN`)
- `analyst` (`ANALYST`)
- `client` (`CLIENT`, `client_id = client-1`)

## Running Tests

Tests require a separate PostgreSQL database whose name ends with `_test` (e.g. `ledgerly_test`) configured via `LEDGERLY_TEST_DB_URL`, `LEDGERLY_TEST_DB_USER`, `LEDGERLY_TEST_DB_PASSWORD`, and `LEDGERLY_TEST_APP_DB_PASSWORD`:

```powershell
cd server
.\mvnw.cmd test
```
