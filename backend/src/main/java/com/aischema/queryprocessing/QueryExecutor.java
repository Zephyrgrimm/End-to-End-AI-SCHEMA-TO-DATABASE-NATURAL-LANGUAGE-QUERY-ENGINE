package com.aischema.queryprocessing;

import com.aischema.databasecreation.SQLConverter;
import com.aischema.queryprocessing.SQLValidator.ValidatedSql;
import com.aischema.rolemanagement.RolePermissionValidator;
import com.aischema.rolemanagement.RoleStructure.RoleDefinition;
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
import java.util.Set;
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

    /** Column metadata and constraints for Database Explorer. */
    public record ColumnDetail(
            String name,
            String type,
            boolean primaryKey,
            boolean nullable,
            boolean unique,
            String foreignKey) {}

    /** Table metadata and first-10-row preview for Database Explorer. */
    public record TablePreview(
            String tableName,
            List<ColumnDetail> columns,
            List<String> previewColumns,
            List<List<Object>> previewRows) {}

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
                List<List<Object>> rows = readRows(validated.executableSql(), columns);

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

    /** Returns base table names in app_data visible to the active role. */
    public List<String> listAppDataTables(RoleDefinition role) {
        try {
            List<String> all = readOnlyTx.execute(status -> jdbcTemplate.queryForList(
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = ? AND table_type = 'BASE TABLE' ORDER BY table_name",
                    String.class,
                    SQLConverter.SCHEMA_NAME));
            if (all == null) {
                return List.of();
            }
            if (role == null || role.unrestricted()) {
                return all;
            }
            return all.stream().filter(t -> role.allowedTables().contains(t)).toList();
        } catch (Exception e) {
            log.warn("Failed to list app_data tables: {}", e.getMessage());
            throw new AppException(HttpStatus.CONFLICT,
                    "Database not set up yet or PostgreSQL is unavailable.");
        }
    }

    /** Returns column constraints and a role-restricted 10-row preview for a validated app_data table. */
    public TablePreview inspectTable(
            String tableName, RoleDefinition role, RolePermissionValidator rpv, TableStructure schema) {
        if (role != null && !role.unrestricted() && !role.allowedTables().contains(tableName)) {
            throw new AppException(HttpStatus.FORBIDDEN,
                    "Role '" + role.name() + "' does not have access to table '" + tableName + "'.");
        }

        try {
            return readOnlyTx.execute(status -> {
                Integer exists = tableName == null ? 0 : jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_type = 'BASE TABLE' AND table_name = ?",
                        Integer.class, SQLConverter.SCHEMA_NAME, tableName);
                if (exists == null || exists == 0) {
                    throw new AppException(HttpStatus.NOT_FOUND, "Table does not exist in app_data.");
                }
                jdbcTemplate.execute("SET LOCAL statement_timeout = '" + timeoutSeconds + "s'");

                Set<String> pkCols = new java.util.HashSet<>();
                Set<String> uniqueCols = new java.util.HashSet<>();
                Map<String, String> fkMap = new HashMap<>();
                jdbcTemplate.query(
                        """
                        SELECT tc.constraint_type, kcu.column_name,
                               ccu.table_name AS foreign_table, ccu.column_name AS foreign_column
                        FROM information_schema.table_constraints tc
                        JOIN information_schema.key_column_usage kcu
                          ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema
                        LEFT JOIN information_schema.constraint_column_usage ccu
                          ON tc.constraint_name = ccu.constraint_name AND tc.constraint_schema = ccu.table_schema
                        WHERE tc.table_schema = ? AND tc.table_name = ?
                          AND tc.constraint_type IN ('PRIMARY KEY', 'UNIQUE', 'FOREIGN KEY')
                        """,
                        rs -> {
                            String type = rs.getString("constraint_type");
                            String col = rs.getString("column_name");
                            if ("PRIMARY KEY".equals(type)) {
                                pkCols.add(col);
                            } else if ("UNIQUE".equals(type)) {
                                uniqueCols.add(col);
                            } else if ("FOREIGN KEY".equals(type)) {
                                fkMap.put(col, rs.getString("foreign_table") + "." + rs.getString("foreign_column"));
                            }
                        },
                        SQLConverter.SCHEMA_NAME, tableName);

                List<ColumnDetail> columnDetails = jdbcTemplate.query(
                        """
                        SELECT column_name, data_type, character_maximum_length, numeric_precision, numeric_scale, is_nullable
                        FROM information_schema.columns
                        WHERE table_schema = ? AND table_name = ?
                        ORDER BY ordinal_position
                        """,
                        (rs, rowNum) -> {
                            String name = rs.getString("column_name");
                            String formattedType = formatPgType(
                                    rs.getString("data_type"),
                                    (Integer) rs.getObject("character_maximum_length"),
                                    (Integer) rs.getObject("numeric_precision"),
                                    (Integer) rs.getObject("numeric_scale"));
                            boolean nullable = "YES".equalsIgnoreCase(rs.getString("is_nullable"));
                            return new ColumnDetail(name, formattedType, pkCols.contains(name),
                                    nullable, uniqueCols.contains(name), fkMap.get(name));
                        },
                        SQLConverter.SCHEMA_NAME, tableName);

                List<String> allowedCols = (role != null && role.allowedColumns() != null)
                        ? role.allowedColumns().get(tableName)
                        : null;
                List<ColumnDetail> filteredDetails = allowedCols == null
                        ? columnDetails
                        : columnDetails.stream().filter(c -> allowedCols.contains(c.name())).toList();

                String selectCols = filteredDetails.stream()
                        .map(c -> SQLConverter.quote(c.name()))
                        .collect(java.util.stream.Collectors.joining(", "));
                if (selectCols.isEmpty()) {
                    throw new AppException(HttpStatus.FORBIDDEN,
                            "Role '" + role.name() + "' has no accessible columns in '" + tableName + "'.");
                }
                String previewSql = "SELECT " + selectCols + " FROM " + SQLConverter.quote(SQLConverter.SCHEMA_NAME)
                        + "." + SQLConverter.quote(tableName) + " LIMIT 10";
                if (role != null && rpv != null && schema != null) {
                    previewSql = rpv.validatePermissions(previewSql, role, schema);
                }
                List<String> previewCols = new ArrayList<>();
                List<List<Object>> previewRows = readRows(previewSql, previewCols);
                return new TablePreview(tableName, filteredDetails, previewCols, previewRows);
            });
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to inspect table {}: {}", tableName, e.getMessage());
            throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Could not load table details.");
        }
    }

    private List<List<Object>> readRows(String sql, List<String> columnsOut) {
        List<List<Object>> rows = jdbcTemplate.query(sql, rs -> {
            ResultSetMetaData meta = rs.getMetaData();
            int colCount = meta.getColumnCount();
            for (int i = 1; i <= colCount; i++) {
                columnsOut.add(meta.getColumnLabel(i));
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
        return rows == null ? List.of() : rows;
    }

    private static String formatPgType(String dataType, Integer charLen, Integer numPrec, Integer numScale) {
        String lower = dataType == null ? "" : dataType.toLowerCase(Locale.ROOT);
        if ("character varying".equals(lower)) {
            return charLen != null ? "VARCHAR(" + charLen + ")" : "VARCHAR";
        }
        if ("numeric".equals(lower)) {
            return (numPrec != null && numScale != null) ? "NUMERIC(" + numPrec + ", " + numScale + ")" : "NUMERIC";
        }
        if (lower.startsWith("timestamp")) {
            return "TIMESTAMP";
        }
        return lower.toUpperCase(Locale.ROOT);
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
