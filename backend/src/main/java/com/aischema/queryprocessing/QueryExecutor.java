package com.aischema.queryprocessing;

import com.aischema.databasecreation.SQLConverter;
import com.aischema.queryprocessing.SQLValidator.ValidatedSql;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.sql.Date;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Verifies PostgreSQL setup against the frozen schema and executes validated queries read-only. */
@Component
public class QueryExecutor {

    private static final Logger log = LoggerFactory.getLogger(QueryExecutor.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate readOnlyTx;
    private final int timeoutSeconds;

    /** Holds the raw rows, columns, and count summary from executing a query. */
    public record ExecutionResult(
            List<String> columns,
            List<List<Object>> rows,
            int displayedRows,
            long totalRows,
            boolean truncated,
            String message) {}

    /** Injects JdbcTemplate, transaction manager, and query timeout. */
    public QueryExecutor(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            @Value("${query.timeout-seconds:5}") int timeoutSeconds) {
        this.jdbcTemplate = jdbcTemplate;
        this.readOnlyTx = new TransactionTemplate(transactionManager);
        this.readOnlyTx.setReadOnly(true);
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 5;
    }

    /** Verifies that app_data tables, columns, and types in PostgreSQL match the frozen schema. */
    public void verifyDatabaseReady(TableStructure schema) {
        Map<String, Map<String, String>> actual = new HashMap<>();
        try {
            jdbcTemplate.query(
                    "SELECT table_name, column_name, data_type FROM information_schema.columns WHERE table_schema = ?",
                    rs -> {
                        String tbl = rs.getString("table_name");
                        String col = rs.getString("column_name");
                        String type = rs.getString("data_type");
                        actual.computeIfAbsent(tbl, k -> new HashMap<>()).put(col, type);
                    },
                    SQLConverter.SCHEMA_NAME);
        } catch (Exception e) {
            log.warn("Database setup check failed: {}", e.getMessage());
            throw new AppException(HttpStatus.CONFLICT,
                    "Database not set up yet. Please freeze a schema and run database setup first.");
        }

        for (Table table : schema.tables()) {
            Map<String, String> actualCols = actual.get(table.name());
            if (actualCols == null) {
                throw new AppException(HttpStatus.CONFLICT,
                        "Database not set up yet. Please freeze a schema and run database setup first.");
            }
            for (Column col : table.columns()) {
                String actualType = actualCols.get(col.name());
                if (actualType == null || !matchesPostgresType(col.type(), actualType)) {
                    throw new AppException(HttpStatus.CONFLICT,
                            "Database does not match the current frozen schema. Please run database setup again.");
                }
            }
        }
    }

    /** Executes the validated SQL inside a read-only transaction with statement_timeout and search_path set. */
    public ExecutionResult execute(ValidatedSql validated) {
        try {
            return readOnlyTx.execute(status -> {
                jdbcTemplate.execute("SET LOCAL statement_timeout = '" + timeoutSeconds + "s'");
                jdbcTemplate.execute("SET LOCAL search_path = " + SQLConverter.SCHEMA_NAME);

                List<String> columns = new ArrayList<>();
                List<List<Object>> rows = jdbcTemplate.query(validated.executableSql(), rs -> {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    for (int i = 1; i <= colCount; i++) {
                        columns.add(meta.getColumnLabel(i));
                    }
                    List<List<Object>> list = new ArrayList<>();
                    while (rs.next()) {
                        List<Object> row = new ArrayList<>(colCount);
                        for (int i = 1; i <= colCount; i++) {
                            row.add(toJsonFriendlyValue(rs.getObject(i)));
                        }
                        list.add(row);
                    }
                    return list;
                });

                if (rows == null) {
                    rows = List.of();
                }

                int displayed = rows.size();
                long total = displayed;
                boolean truncated = false;
                if (displayed == SQLValidator.MAX_ROWS) {
                    Long count = jdbcTemplate.queryForObject(validated.countSql(), Long.class);
                    if (count != null) {
                        total = count;
                        truncated = total > displayed;
                    }
                }

                String message = truncated
                        ? displayed + " records displayed out of " + total + " matching records"
                        : displayed + (displayed == 1 ? " record" : " records");
                return new ExecutionResult(columns, rows, displayed, total, truncated, message);
            });
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            throw mapSqlException(e);
        }
    }

    private static boolean matchesPostgresType(ColumnType expected, String pgType) {
        String lower = pgType.toLowerCase(Locale.ROOT);
        return switch (expected) {
            case INTEGER -> "integer".equals(lower);
            case BIGINT -> "bigint".equals(lower);
            case VARCHAR -> "character varying".equals(lower);
            case TEXT -> "text".equals(lower);
            case NUMERIC -> "numeric".equals(lower);
            case BOOLEAN -> "boolean".equals(lower);
            case DATE -> "date".equals(lower);
            case TIMESTAMP -> lower.startsWith("timestamp");
        };
    }

    private static Object toJsonFriendlyValue(Object val) {
        if (val instanceof Date d) {
            return d.toLocalDate().toString();
        }
        if (val instanceof Timestamp ts) {
            return ts.toLocalDateTime().toString();
        }
        if (val != null && val.getClass().getName().startsWith("org.postgresql.")) {
            return val.toString();
        }
        return val;
    }

    private static AppException mapSqlException(Exception e) {
        String sqlState = findSqlState(e);
        log.warn("Query execution failed (SQLState={}): {}", sqlState, e.getMessage());
        if ("42P01".equals(sqlState)) {
            return new AppException(HttpStatus.UNPROCESSABLE_CONTENT, "The query used a table that does not exist.");
        }
        if ("42703".equals(sqlState)) {
            return new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The query used a column that does not exist. Try rephrasing.");
        }
        if ("57014".equals(sqlState)) {
            return new AppException(HttpStatus.UNPROCESSABLE_CONTENT, "The query took too long and was stopped.");
        }
        return new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                "The query could not be run. Try rephrasing the question.");
    }

    private static String findSqlState(Throwable t) {
        while (t != null) {
            if (t instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            t = t.getCause();
        }
        return null;
    }
}
