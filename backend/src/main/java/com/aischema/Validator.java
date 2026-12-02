package com.aischema;

import com.aischema.SchemaDefinition.Column;
import com.aischema.SchemaDefinition.ColumnType;
import com.aischema.SchemaDefinition.Table;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/**
 * Cleans user prompts and validates generated or edited database schemas.
 */
public class Validator {

    private static final int MIN_INPUT_CHARS = 10;
    private static final int MAX_INPUT_CHARS = 2000;

    private static final int MAX_IDENTIFIER_LENGTH = 63;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final Pattern CONTROL_CHARS_PATTERN = Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]");

    private static final Set<String> RESERVED_WORDS = Set.of(
            "all", "analyse", "analyze", "and", "any", "array", "as", "asc", "both",
            "case", "cast", "check", "collate", "column", "constraint", "create",
            "current_date", "current_time", "current_timestamp", "current_user",
            "default", "desc", "distinct", "do", "else", "end", "except", "false",
            "fetch", "for", "foreign", "from", "grant", "group", "having", "in",
            "index", "initially", "intersect", "into", "key", "leading", "limit",
            "localtime", "localtimestamp", "not", "null", "offset", "on", "only",
            "or", "order", "placing", "primary", "references", "returning", "select",
            "session_user", "some", "symmetric", "table", "then", "to", "trailing",
            "true", "union", "unique", "user", "using", "variadic", "when", "where",
            "window", "with"
    );

    /**
     * Cleans the user's raw prompt, checks its length, and wraps it in data tags for Gemini.
     */
    public static String cleanInput(String rawText) {
        String text = rawText == null ? "" : rawText;
        text = CONTROL_CHARS_PATTERN.matcher(text).replaceAll("");
        text = text.replace("\r\n", "\n").replace("\r", "\n");
        text = text.replaceAll("[ \\t]+", " ");
        text = text.replaceAll("\\n[ \\t]*\\n+", "\n");
        text = text.trim();

        if (text.length() < MIN_INPUT_CHARS) {
            throw new ErrorHandling.InputError(
                    "Please describe your app in a bit more detail, for example: "
                            + "'An order management system with customers and orders'."
            );
        }
        if (text.length() > MAX_INPUT_CHARS) {
            throw new ErrorHandling.InputError(
                    "Your description is too long. Please keep it under " + MAX_INPUT_CHARS + " characters."
            );
        }
        return "<user_description>" + text + "</user_description>";
    }

    /**
     * Converts a JSON parsing exception into a short, friendly list of error messages.
     */
    public static List<String> describeParseError(Exception e) {
        if (e instanceof UnrecognizedPropertyException upe) {
            return List.of("Unknown field '" + upe.getPropertyName() + "'. Please remove or fix this field name.");
        }
        if (e instanceof InvalidFormatException ife) {
            if (ife.getTargetType() == ColumnType.class) {
                String allowed = Arrays.stream(ColumnType.values())
                        .map(Enum::name)
                        .collect(Collectors.joining(", "));
                return List.of("Invalid column type '" + ife.getValue() + "'. Allowed types are: " + allowed + ".");
            }
            return List.of("A field has an invalid value. Please check that numbers, booleans, and text values are formatted properly.");
        }
        if (e instanceof MismatchedInputException) {
            return List.of("The schema structure does not match the expected format. Please check objects, arrays, and field types.");
        }
        if (e instanceof JacksonException) {
            return List.of("The schema is not valid JSON. Please check for syntax errors such as missing quotes or commas.");
        }
        return List.of("The schema could not be read. Please check the JSON format and field names.");
    }

    /**
     * Validates a SchemaDefinition against all required-field and relational rules.
     */
    public static List<String> validateSchema(SchemaDefinition schema) {
        // Check 0 runs first because Java records silently fill missing fields with null.
        List<String> requiredErrors = checkRequiredFields(schema);
        if (!requiredErrors.isEmpty()) {
            return requiredErrors;
        }

        List<String> errors = new ArrayList<>();
        List<Table> tables = schema.tables();

        checkTableCountAndDuplicates(tables, errors);
        Map<String, Table> tableMap = indexTables(tables);
        Map<String, Column> primaryKeyMap = indexPrimaryKeys(tables);

        for (Table table : tables) {
            validateTable(table, tableMap, primaryKeyMap, errors);
        }

        checkConnectivity(tables, errors);
        return errors;
    }

    /**
     * Check 0: ensures all mandatory fields are present and non-null before deeper checks run.
     */
    private static List<String> checkRequiredFields(SchemaDefinition schema) {
        List<String> errors = new ArrayList<>();
        if (schema == null || schema.tables() == null) {
            errors.add("Schema is missing the required field 'tables'.");
            return errors;
        }

        List<Table> tables = schema.tables();
        for (int i = 0; i < tables.size(); i++) {
            Table table = tables.get(i);
            if (table == null) {
                errors.add("Table #" + (i + 1) + " must not be null.");
                continue;
            }
            String tableLabel = (table.name() == null || table.name().isBlank())
                    ? "table #" + (i + 1)
                    : table.name();

            if (table.name() == null || table.name().isBlank()) {
                errors.add("Table #" + (i + 1) + " is missing the required field 'name'.");
            }
            if (table.columns() == null) {
                errors.add("Table '" + tableLabel + "' is missing the required field 'columns'.");
                continue;
            }

            List<Column> columns = table.columns();
            for (int j = 0; j < columns.size(); j++) {
                Column col = columns.get(j);
                if (col == null) {
                    errors.add("Column #" + (j + 1) + " in table '" + tableLabel + "' must not be null.");
                    continue;
                }
                String colLabel = (col.name() == null || col.name().isBlank())
                        ? tableLabel + ".column #" + (j + 1)
                        : tableLabel + "." + col.name();

                if (col.name() == null || col.name().isBlank()) {
                    errors.add("Column #" + (j + 1) + " in table '" + tableLabel + "' is missing the required field 'name'.");
                }
                if (col.type() == null) {
                    errors.add("Column '" + colLabel + "' is missing the required field 'type'.");
                }
                if (col.primaryKey() == null) {
                    errors.add("Column '" + colLabel + "' is missing the required field 'primary_key'.");
                }
                if (col.nullable() == null) {
                    errors.add("Column '" + colLabel + "' is missing the required field 'nullable'.");
                }
                if (col.unique() == null) {
                    errors.add("Column '" + colLabel + "' is missing the required field 'unique'.");
                }
            }
        }
        return errors;
    }

    /**
     * Checks 1 & 2: verifies at least 2 tables exist and no table names are duplicated.
     */
    private static void checkTableCountAndDuplicates(List<Table> tables, List<String> errors) {
        if (tables.size() < 2) {
            errors.add("Schema must contain at least 2 tables (found " + tables.size() + ").");
        }
        Set<String> seenTables = new HashSet<>();
        for (Table table : tables) {
            if (!seenTables.add(table.name())) {
                errors.add("Duplicate table name '" + table.name() + "'. Every table must have a unique name.");
            }
        }
    }

    /**
     * Checks 2–9 for a single table and all of its columns.
     */
    private static void validateTable(
            Table table,
            Map<String, Table> tableMap,
            Map<String, Column> primaryKeyMap,
            List<String> errors
    ) {
        String tableName = table.name();
        validateIdentifier("Table", tableName, errors);

        List<Column> columns = table.columns();
        if (columns.isEmpty()) {
            errors.add("Table '" + tableName + "' must have at least one column.");
            return;
        }

        Set<String> seenColumns = new HashSet<>();
        List<Column> primaryKeys = new ArrayList<>();

        for (Column col : columns) {
            String colPath = tableName + "." + col.name();
            if (!seenColumns.add(col.name())) {
                errors.add("Table '" + tableName + "' has a duplicate column name '" + col.name() + "'.");
            }
            validateIdentifier("Column '" + colPath + "'", col.name(), errors);

            if (Boolean.TRUE.equals(col.primaryKey())) {
                primaryKeys.add(col);
            }

            validateColumnTypeConstraints(colPath, col, errors);
            validateForeignKey(colPath, col, tableMap, primaryKeyMap, errors);
            validateAllowedValues(colPath, col, errors);
        }

        validatePrimaryKeyRules(tableName, primaryKeys, errors);
    }

    /**
     * Checks 4 & 5: verifies identifier format (snake_case, <= 63 chars) and rejects PostgreSQL reserved words.
     */
    private static void validateIdentifier(String label, String name, List<String> errors) {
        if (name.length() > MAX_IDENTIFIER_LENGTH) {
            errors.add(label + " name '" + name + "' exceeds the maximum length of " + MAX_IDENTIFIER_LENGTH + " characters.");
        }
        if (!IDENTIFIER_PATTERN.matcher(name).matches()) {
            errors.add(label + " name '" + name + "' must be snake_case (start with a lowercase letter, using only lowercase letters, digits, and underscores).");
        }
        if (RESERVED_WORDS.contains(name.toLowerCase())) {
            errors.add(label + " name '" + name + "' is a PostgreSQL reserved word. Use a different name.");
        }
    }

    /**
     * Check 6: ensures every table has exactly one INTEGER, non-null, non-FK primary key.
     */
    private static void validatePrimaryKeyRules(String tableName, List<Column> primaryKeys, List<String> errors) {
        if (primaryKeys.size() != 1) {
            errors.add("Table '" + tableName + "' must have exactly 1 primary key column (found " + primaryKeys.size() + ").");
            return;
        }
        Column pk = primaryKeys.get(0);
        String pkPath = tableName + "." + pk.name();
        if (pk.type() != ColumnType.INTEGER) {
            errors.add("Primary key '" + pkPath + "' must have type INTEGER (found " + pk.type() + ").");
        }
        if (Boolean.TRUE.equals(pk.nullable())) {
            errors.add("Primary key '" + pkPath + "' must have nullable set to false.");
        }
        if (pk.foreignKey() != null) {
            errors.add("Primary key '" + pkPath + "' must not also be a foreign key.");
        }
    }

    /**
     * Check 7: enforces length for VARCHAR, precision/scale for NUMERIC, and nulls for other types.
     */
    private static void validateColumnTypeConstraints(String colPath, Column col, List<String> errors) {
        ColumnType type = col.type();
        if (type == ColumnType.VARCHAR) {
            if (col.length() == null || col.length() <= 0) {
                errors.add("Column '" + colPath + "' has type VARCHAR and must specify a positive 'length'.");
            }
            if (col.precision() != null || col.scale() != null) {
                errors.add("Column '" + colPath + "' has type VARCHAR and must set 'precision' and 'scale' to null.");
            }
        } else if (type == ColumnType.NUMERIC) {
            if (col.precision() == null || col.precision() <= 0) {
                errors.add("Column '" + colPath + "' has type NUMERIC and must specify a positive 'precision'.");
            }
            if (col.scale() == null || col.scale() < 0) {
                errors.add("Column '" + colPath + "' has type NUMERIC and must specify a non-negative 'scale'.");
            } else if (col.precision() != null && col.scale() > col.precision()) {
                errors.add("Column '" + colPath + "' has 'scale' (" + col.scale() + ") greater than 'precision' (" + col.precision() + ").");
            }
            if (col.length() != null) {
                errors.add("Column '" + colPath + "' has type NUMERIC and must set 'length' to null.");
            }
        } else {
            if (col.length() != null || col.precision() != null || col.scale() != null) {
                errors.add("Column '" + colPath + "' has type " + type + " and must set 'length', 'precision', and 'scale' to null.");
            }
        }
    }

    /**
     * Check 8: validates foreign_key format, target table/column existence, PK target, and type match.
     */
    private static void validateForeignKey(
            String colPath,
            Column col,
            Map<String, Table> tableMap,
            Map<String, Column> primaryKeyMap,
            List<String> errors
    ) {
        String fk = col.foreignKey();
        if (fk == null) {
            return;
        }
        String[] parts = fk.split("\\.", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            errors.add("Column '" + colPath + "' has invalid foreign_key '" + fk + "'. Expected 'table.column' format.");
            return;
        }

        String targetTableName = parts[0];
        String targetColName = parts[1];
        Table targetTable = tableMap.get(targetTableName);
        if (targetTable == null) {
            errors.add("Column '" + colPath + "' references unknown table '" + targetTableName + "' in foreign_key '" + fk + "'.");
            return;
        }

        Column targetColumn = targetTable.columns().stream()
                .filter(c -> c.name().equals(targetColName))
                .findFirst()
                .orElse(null);
        if (targetColumn == null) {
            errors.add("Column '" + colPath + "' references unknown column '" + targetColName + "' in table '" + targetTableName + "'.");
            return;
        }

        Column targetPk = primaryKeyMap.get(targetTableName);
        if (targetPk == null || !targetPk.name().equals(targetColName)) {
            errors.add("Column '" + colPath + "' foreign_key '" + fk + "' must reference the primary key of table '" + targetTableName + "'.");
        }

        if (col.type() != targetColumn.type()) {
            errors.add("Column '" + colPath + "' has type " + col.type() + " which does not match referenced column '" + fk + "' (" + targetColumn.type() + ").");
        }
    }

    /**
     * Check 9: validates allowed_values when present (VARCHAR/TEXT only, non-empty, unique, fits length).
     */
    private static void validateAllowedValues(String colPath, Column col, List<String> errors) {
        List<String> values = col.allowedValues();
        if (values == null) {
            return;
        }
        if (col.type() != ColumnType.VARCHAR && col.type() != ColumnType.TEXT) {
            errors.add("Column '" + colPath + "' has 'allowed_values', which is only allowed on VARCHAR or TEXT columns.");
        }
        if (values.isEmpty()) {
            errors.add("Column '" + colPath + "' has an empty 'allowed_values' list. Use null if not applicable.");
            return;
        }

        Set<String> seen = new HashSet<>();
        for (String val : values) {
            if (val == null || val.isBlank()) {
                errors.add("Column '" + colPath + "' contains an empty value in 'allowed_values'.");
                continue;
            }
            if (!seen.add(val)) {
                errors.add("Column '" + colPath + "' contains duplicate value '" + val + "' in 'allowed_values'.");
            }
            if (col.type() == ColumnType.VARCHAR && col.length() != null && col.length() > 0 && val.length() > col.length()) {
                errors.add("Column '" + colPath + "' has allowed_values entry '" + val + "' exceeding VARCHAR length " + col.length() + ".");
            }
        }
    }

    /**
     * Check 10: ensures every table is connected to at least one other table via a foreign key.
     */
    private static void checkConnectivity(List<Table> tables, List<String> errors) {
        Set<String> tableNames = new HashSet<>();
        for (Table table : tables) {
            tableNames.add(table.name());
        }

        Set<String> connected = new HashSet<>();
        for (Table table : tables) {
            for (Column col : table.columns()) {
                if (col.foreignKey() == null) {
                    continue;
                }
                String[] parts = col.foreignKey().split("\\.", -1);
                if (parts.length == 2 && tableNames.contains(parts[0]) && !parts[0].equals(table.name())) {
                    connected.add(table.name());
                    connected.add(parts[0]);
                }
            }
        }

        for (Table table : tables) {
            if (!connected.contains(table.name())) {
                errors.add("Table '" + table.name() + "' is disconnected. Every table must be linked to at least one other table via a foreign key.");
            }
        }
    }

    /**
     * Indexes tables by name for fast foreign-key lookup.
     */
    private static Map<String, Table> indexTables(List<Table> tables) {
        Map<String, Table> map = new HashMap<>();
        for (Table table : tables) {
            map.putIfAbsent(table.name(), table);
        }
        return map;
    }

    /**
     * Indexes each table's first primary key column for fast foreign-key target verification.
     */
    private static Map<String, Column> indexPrimaryKeys(List<Table> tables) {
        Map<String, Column> map = new HashMap<>();
        for (Table table : tables) {
            for (Column col : table.columns()) {
                if (Boolean.TRUE.equals(col.primaryKey())) {
                    map.putIfAbsent(table.name(), col);
                    break;
                }
            }
        }
        return map;
    }
}
