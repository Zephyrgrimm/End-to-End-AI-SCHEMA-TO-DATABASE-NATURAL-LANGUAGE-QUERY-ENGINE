# AI Schema-to-Database — Phase 1: Prompt-to-Schema Generator

Phase 1 converts a plain-English application description into a validated relational database schema in JSON format using Google Gemini, lets you review and edit the JSON in a simple web page, and freezes the validated schema to `schema/frozen_schema.json` for later phases.

## Prerequisites

- **Java 27** (or **Java 25 LTS**) JDK installed and on your `PATH`.
- Maven is **not** required — the Maven Wrapper (`mvnw` / `mvnw.cmd`) is included in `backend/`.
- A **Google Gemini API key**.

## Setup

1. Copy `.env.example` to `.env` in the project root:
   ```bash
   cp .env.example .env
   ```
2. Open `.env` and replace `your_key_here` with your real `GEMINI_API_KEY`.

## Run

Run the application from inside the `backend/` folder:

- **Windows:**
  ```powershell
  cd backend
  .\mvnw.cmd spring-boot:run
  ```
- **macOS / Linux:**
  ```bash
  cd backend
  ./mvnw spring-boot:run
  ```

Then open [http://localhost:8080](http://localhost:8080) in your browser.

## How It Works

1. **Generate:** Enter an app description and click **Generate Schema**. The backend cleans the input, calls Gemini with structured output, validates the schema, and automatically retries if validation errors occur.
2. **Edit:** Review or edit the returned JSON directly in the text area.
3. **Validate & Freeze:** Click **Validate and Freeze**. The backend re-validates the edited JSON and writes it to `schema/frozen_schema.json`.

## Project Structure

```text
ai-schema-to-db/
├── backend/
│   ├── src/main/java/com/aischema/
│   │   ├── SchemaApplication.java    # Spring Boot entry point
│   │   ├── SchemaController.java     # REST endpoints and workflow coordinator
│   │   ├── GeminiService.java        # Gemini client and structured JSON caller
│   │   ├── Validator.java            # Input cleaning and schema validation rules
│   │   ├── SchemaDefinition.java     # Schema Java records and JSON helpers
│   │   └── ErrorHandling.java        # Custom exceptions and global JSON error handler
│   ├── src/main/resources/
│   │   ├── application.properties    # Spring, Gemini, and static resource settings
│   │   └── system_prompt.txt         # System prompt / JSON guidance for Gemini
│   ├── .mvn/ + mvnw + mvnw.cmd       # Maven Wrapper
│   └── pom.xml                       # Maven build configuration
├── frontend/
│   └── index.html                    # Simple test page for generating and freezing schemas
├── schema/
│   └── frozen_schema.json            # Output file written when a schema is frozen
├── .env.example                      # Template for environment variables
├── .gitignore                        # Git ignore rules
└── README.md                         # Setup and usage instructions
```
