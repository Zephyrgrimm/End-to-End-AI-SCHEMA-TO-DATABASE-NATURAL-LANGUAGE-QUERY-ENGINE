# AI Schema-to-Database & Natural Language Query Engine

Converts a plain-English application description into a validated relational schema (Phase 1), creates and populates PostgreSQL tables with realistic sample data (Phase 2), and translates natural-language questions into validated read-only SQL queries (Phase 3).

## Prerequisites

- **Java 27** (or **Java 25 LTS**) JDK installed and on your `PATH` (Maven Wrapper is included in `backend/`).
- A **Groq API key** from [https://console.groq.com/keys](https://console.groq.com/keys).
- **PostgreSQL** (required for Phase 2 database setup; Phase 1 still starts and runs without PostgreSQL).

## Setup

1. Copy `.env.example` to `.env` in the project root:
   ```bash
   cp .env.example .env
   ```
2. Set `GROQ_API_KEY` in `.env` (default `GROQ_MODEL` is `openai/gpt-oss-120b`).
3. Create the PostgreSQL user and database for Phase 2:
   ```sql
   CREATE USER aischema_user WITH PASSWORD 'choose_a_password';
   CREATE DATABASE aischema OWNER aischema_user;
   ```
4. Set `DB_URL`, `DB_USER`, and `DB_PASSWORD` in `.env` (and optionally `QUERY_TIMEOUT_SECONDS`, default `5`).

## Run & Flow

Run from `backend/` (`.\mvnw.cmd spring-boot:run` on Windows, `./mvnw spring-boot:run` on macOS/Linux) or run `start.bat`, then open [http://localhost:8080](http://localhost:8080).

1. **Generate & Edit (Phase 1):** Describe your app, click **Generate Schema**, and edit the JSON if needed.
2. **Freeze (`POST /freeze-schema`):** Validates the JSON and writes `schema/frozen_schema.json`.
3. **Create & Seed (`POST /setup-database`):** Automatically runs after freezing. Loads `schema/frozen_schema.json`, creates tables in PostgreSQL schema `app_data`, seeds 50–100 rows per table, adds foreign keys, and returns `{"message", "ready_for_phase_3": true, "tables": [{"name", "rows"}, ...]}`.
4. **Query (`POST /query`):** Accepts `{"question": "..."}`, asks Groq for a single PostgreSQL `SELECT`, validates and caps it to at most 100 rows using JSqlParser (`SQLValidator`), runs it inside a read-only transaction with `statement_timeout` (`QUERY_TIMEOUT_SECONDS`, default `5`), and returns columns, rows, counts, SQL, and timings.

> **Security Note:** While the original problem statement mentions database-user permissions, this implementation uses application-side SQL validation (`SQLValidator`) as agreed with the team lead. The always-on read-only transaction and statement timeout are additional safeguards, not a replacement for database-user permissions.

> **Warning:** Running database setup again **replaces all tables and data in the `app_data` schema**. Nothing outside `app_data` is touched.

## Tests

```powershell
cd backend
.\mvnw.cmd test
```

## Project Structure

```text
ai-schema-to-db/
├── backend/src/main/java/com/aischema/
│   ├── ServerBoot.java                      # Spring Boot entry point
│   ├── WorkflowManager.java                 # POST /setup-database coordinator
│   ├── schemacreation/
│   │   ├── SchemaMain.java                  # POST /generate-schema and /freeze-schema
│   │   ├── TableStructure.java              # Schema records and JSON helpers
│   │   ├── GroqService.java                 # Groq HTTP client and structured JSON caller
│   │   ├── Validator.java                   # Input cleaning and schema validation rules
│   │   └── ErrorHandling.java               # AppException and global JSON error handler
│   └── databasecreation/
│       ├── DatabaseMain.java                # Transactional Phase 2 orchestrator
│       ├── SchemaConverter.java             # Loads and re-validates frozen_schema.json
│       ├── SQLConverter.java                # Builds PostgreSQL DDL and INSERT statements
│       └── DataGenerator.java               # Seeds, validates, and batch-inserts sample data
│   └── queryprocessing/
│       ├── QueryMain.java                   # POST /query endpoint and workflow
│       ├── SQLGenerator.java                # Prompts Groq for a single SELECT query
│       ├── SQLValidator.java                # JSqlParser AST validation and 100-row cap
│       ├── QueryExecutor.java               # Setup check, read-only execution, error mapping
│       └── QueryResult.java                 # JSON response record for /query
├── frontend/index.html                      # Single-page UI for Phase 1 & Phase 2
├── schema/frozen_schema.json                # Frozen schema written by /freeze-schema
└── .env.example                             # Environment variable template
```

## Current Limitations

- No automated tests for the frontend or live Groq API calls.
- Automatic retry of invalid SQL using PostgreSQL error feedback is not implemented.
