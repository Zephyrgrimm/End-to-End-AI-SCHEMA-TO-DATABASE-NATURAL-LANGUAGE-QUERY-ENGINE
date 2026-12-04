package com.aischema.databasecreation;

import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Builds safe PostgreSQL DDL and parameterized INSERT strings from a TableStructure. */
public final class SQLConverter {

    public static final String SCHEMA_NAME = "app_data";

    private SQLConverter() {}

    /** Returns statements to drop and recreate the app_data schema. */
    public static List<String> resetSchemaStatements() {
        return List.of(
                "DROP SCHEMA IF EXISTS " + quote(SCHEMA_NAME) + " CASCADE",
                "CREATE SCHEMA " + quote(SCHEMA_NAME));
    }

    /** Returns CREATE TABLE statements (without foreign keys) for all tables in the schema. */
    public static List<String> createTableStatements(TableStructure schema) {
        List<String> statements = new ArrayList<>();
        for (Table table : schema.tables()) {
            String cols = table.columns().stream()
                    .map(SQLConverter::columnDefinition)
                    .collect(Collectors.joining(", "));
            statements.add("CREATE TABLE " + qualifiedTable(table.name()) + " (" + cols + ")");
        }
        return statements;
    }

    /** Returns a parameterized INSERT statement for the given table. */
    public static String insertStatement(Table table) {
        String cols = table.columns().stream()
                .map(c -> quote(c.name()))
                .collect(Collectors.joining(", "));
        String placeholders = table.columns().stream()
                .map(c -> "?")
                .collect(Collectors.joining(", "));
        return "INSERT INTO " + qualifiedTable(table.name()) + " (" + cols + ") VALUES (" + placeholders + ")";
    }

    /** Returns ALTER TABLE ADD FOREIGN KEY statements for every foreign-key column. */
    public static List<String> foreignKeyStatements(TableStructure schema) {
        List<String> statements = new ArrayList<>();
        for (Table table : schema.tables()) {
            for (Column col : table.columns()) {
                if (col.foreignKey() == null) {
                    continue;
                }
                String[] parts = col.foreignKey().split("\\.", -1);
                statements.add("ALTER TABLE " + qualifiedTable(table.name())
                        + " ADD FOREIGN KEY (" + quote(col.name()) + ") REFERENCES "
                        + qualifiedTable(parts[0]) + " (" + quote(parts[1]) + ")");
            }
        }
        return statements;
    }

    /** Double-quotes a SQL identifier, escaping any embedded double quotes. */
    public static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** Single-quotes a SQL string literal, escaping any embedded single quotes. */
    public static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static String qualifiedTable(String tableName) {
        return quote(SCHEMA_NAME) + "." + quote(tableName);
    }

    private static String columnDefinition(Column col) {
        StringBuilder sb = new StringBuilder(quote(col.name())).append(" ").append(sqlType(col));
        if (Boolean.TRUE.equals(col.primaryKey())) {
            sb.append(" PRIMARY KEY");
        } else {
            if (Boolean.FALSE.equals(col.nullable())) {
                sb.append(" NOT NULL");
            }
            if (Boolean.TRUE.equals(col.unique())) {
                sb.append(" UNIQUE");
            }
        }
        if (col.allowedValues() != null && !col.allowedValues().isEmpty()) {
            String values = col.allowedValues().stream()
                    .map(SQLConverter::literal)
                    .collect(Collectors.joining(", "));
            sb.append(" CHECK (").append(quote(col.name())).append(" IN (").append(values).append("))");
        }
        return sb.toString();
    }

    private static String sqlType(Column col) {
        return switch (col.type()) {
            case INTEGER -> "INTEGER";
            case BIGINT -> "BIGINT";
            case VARCHAR -> "VARCHAR(" + col.length() + ")";
            case TEXT -> "TEXT";
            case NUMERIC -> "NUMERIC(" + col.precision() + ", " + col.scale() + ")";
            case BOOLEAN -> "BOOLEAN";
            case DATE -> "DATE";
            case TIMESTAMP -> "TIMESTAMP";
        };
    }
}
