package com.aischema.databasecreation;

import com.aischema.databasecreation.DataGenerator.GeneratedData;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Orchestrates loading the frozen schema, generating sample data, and creating PostgreSQL tables. */
@Service
public class DatabaseMain {

    private static final Logger log = LoggerFactory.getLogger(DatabaseMain.class);

    private final SchemaConverter schemaConverter;
    private final DataGenerator dataGenerator;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    /** Row count summary for one populated table. */
    public record TableRows(String name, int rows) {}

    /** Summary returned after a successful database setup. */
    public record SetupResult(List<TableRows> tables) {}

    /** Injects schema loader, data generator, JDBC template, and transaction manager. */
    public DatabaseMain(
            SchemaConverter schemaConverter,
            DataGenerator dataGenerator,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate) {
        this.schemaConverter = schemaConverter;
        this.dataGenerator = dataGenerator;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
    }

    /** Loads frozen_schema.json, generates and validates sample data, and writes everything in one transaction. */
    public SetupResult setupDatabase() {
        TableStructure schema = schemaConverter.load();
        GeneratedData data = dataGenerator.generate(schema);

        List<String> validationErrors = dataGenerator.validate(schema, data);
        if (!validationErrors.isEmpty()) {
            log.error("Generated data failed validation: {}", validationErrors);
            throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR, "Generated data failed validation.");
        }

        try {
            transactionTemplate.execute(status -> {
                for (String sql : SQLConverter.resetSchemaStatements()) {
                    jdbcTemplate.execute(sql);
                }
                for (String sql : SQLConverter.createTableStatements(schema)) {
                    jdbcTemplate.execute(sql);
                }
                dataGenerator.insertAll(jdbcTemplate, schema, data);
                for (String sql : SQLConverter.foreignKeyStatements(schema)) {
                    jdbcTemplate.execute(sql);
                }
                return null;
            });
        } catch (CannotGetJdbcConnectionException | CannotCreateTransactionException e) {
            log.error("Could not connect to PostgreSQL: {}", e.getMessage(), e);
            throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not connect to PostgreSQL. Check DB_URL, DB_USER and DB_PASSWORD in .env and make sure PostgreSQL is running.");
        } catch (Exception e) {
            log.error("Database setup failed and was rolled back: {}", e.getMessage(), e);
            throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Database setup failed. The previous data was not changed.");
        }

        List<TableRows> summary = schema.tables().stream()
                .map(t -> new TableRows(t.name(), data.tables().get(t.name()).rows().size()))
                .toList();
        return new SetupResult(summary);
    }
}
