package com.aischema.queryprocessing;

import com.aischema.databasecreation.SchemaConverter;
import com.aischema.queryprocessing.QueryExecutor.ExecutionResult;
import com.aischema.queryprocessing.SQLValidator.ValidatedSql;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** REST endpoint and workflow for Phase 3 natural-language-to-SQL queries. */
@RestController
public class QueryMain {

    private static final int MIN_QUESTION_CHARS = 3;
    private static final int MAX_QUESTION_CHARS = 500;
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]");

    private final SchemaConverter schemaConverter;
    private final SQLGenerator sqlGenerator;
    private final SQLValidator sqlValidator;
    private final QueryExecutor queryExecutor;

    public record QueryRequest(@JsonProperty("question") String question) {}

    /** Injects schema loader, SQL generator, validator, and read-only executor. */
    public QueryMain(
            SchemaConverter schemaConverter,
            SQLGenerator sqlGenerator,
            SQLValidator sqlValidator,
            QueryExecutor queryExecutor) {
        this.schemaConverter = schemaConverter;
        this.sqlGenerator = sqlGenerator;
        this.sqlValidator = sqlValidator;
        this.queryExecutor = queryExecutor;
    }

    /** Translates a plain-English question into validated SQL, runs it read-only, and returns results. */
    @PostMapping("/query")
    public QueryResult query(@RequestBody QueryRequest request) {
        String cleaned = cleanQuestion(request == null ? null : request.question());
        long totalStart = System.nanoTime();

        TableStructure schema = schemaConverter.load();
        queryExecutor.verifyDatabaseReady(schema);

        long llmStart = System.nanoTime();
        String rawSql = sqlGenerator.generateSql(cleaned, schema);
        long llmMs = (System.nanoTime() - llmStart) / 1_000_000L;

        ValidatedSql validated = sqlValidator.validateAndRewrite(rawSql, schema);

        long dbStart = System.nanoTime();
        ExecutionResult exec = queryExecutor.execute(validated);
        long dbMs = (System.nanoTime() - dbStart) / 1_000_000L;

        long totalMs = (System.nanoTime() - totalStart) / 1_000_000L;
        return new QueryResult(
                exec.columns(),
                exec.rows(),
                exec.displayedRows(),
                exec.totalRows(),
                exec.truncated(),
                exec.message(),
                validated.executableSql(),
                llmMs,
                dbMs,
                totalMs);
    }

    private static String cleanQuestion(String raw) {
        String cleaned = CONTROL_CHARS.matcher(raw == null ? "" : raw).replaceAll("")
                .replaceAll("\\s+", " ").trim();
        if (cleaned.length() < MIN_QUESTION_CHARS) {
            throw new AppException(HttpStatus.BAD_REQUEST,
                    "Please enter a question (at least " + MIN_QUESTION_CHARS + " characters).");
        }
        if (cleaned.length() > MAX_QUESTION_CHARS) {
            throw new AppException(HttpStatus.BAD_REQUEST,
                    "Your question is too long. Please keep it under " + MAX_QUESTION_CHARS + " characters.");
        }
        return cleaned;
    }
}
