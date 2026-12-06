package com.aischema.databasecreation;

import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.datafaker.Faker;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Generates, validates, and batch-inserts realistic sample data for a
 * TableStructure.
 */
@Component
public class DataGenerator {

    static final int MIN_RECORDS = 50;
    static final int MAX_RECORDS = 100;
    private static final Set<String> PERSON_TABLES = Set.of(
            "customer", "customers", "user", "users", "member", "members", "employee", "employees",
            "student", "students", "patient", "patients", "author", "authors", "person", "people",
            "staff", "doctor", "doctors");
    private static final List<String> LATER_DATE_WORDS = List.of(
            "return", "end", "delivered", "completed", "closed", "shipped");

    private final long seed;

    /** Holds generated rows for one table. */
    public record TableRows(List<String> columns, List<Object[]> rows) {
    }

    /** Holds generated rows for every table in insertion order. */
    public record GeneratedData(Map<String, TableRows> tables) {
    }

    /** Injects the fixed random seed from application.properties. */
    public DataGenerator(@Value("${phase2.random-seed}") long seed) {
        this.seed = seed;
    }

    /**
     * Generates 50 to 100 realistic rows per table in memory without touching the
     * database.
     */
    public GeneratedData generate(TableStructure schema) {
        Random random = new Random(seed);
        Faker faker = new Faker(Locale.ENGLISH, random);
        List<String> errors = new ArrayList<>();

        Map<String, Integer> counts = decideRowCounts(schema, random, errors);
        if (!errors.isEmpty()) {
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The schema cannot be filled with 50 to 100 valid records.", errors);
        }

        Map<String, TableRows> result = new LinkedHashMap<>();
        for (Table table : schema.tables()) {
            int rowCount = counts.get(table.name());
            List<String> colNames = table.columns().stream().map(Column::name).toList();
            List<Object[]> rows = generateTableRows(table, rowCount, counts, random, faker, errors);
            result.put(table.name(), new TableRows(colNames, rows));
        }

        if (!errors.isEmpty()) {
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The schema cannot be filled with 50 to 100 valid records.", errors);
        }
        return new GeneratedData(result);
    }

    /**
     * Validates generated data against row count, nullability, types, uniqueness,
     * and FKs.
     */
    public List<String> validate(TableStructure schema, GeneratedData data) {
        List<String> errors = new ArrayList<>();
        Map<String, Integer> rowCounts = new HashMap<>();
        for (Table table : schema.tables()) {
            TableRows tr = data.tables().get(table.name());
            int count = tr == null ? 0 : tr.rows().size();
            rowCounts.put(table.name(), count);
            if (count < MIN_RECORDS || count > MAX_RECORDS) {
                errors.add("Table '" + table.name() + "' has " + count + " rows (expected 50 to 100).");
            }
        }

        for (Table table : schema.tables()) {
            TableRows tr = data.tables().get(table.name());
            if (tr == null) {
                continue;
            }
            List<Column> cols = table.columns();
            List<Set<Object>> uniqueSets = new ArrayList<>();
            for (int c = 0; c < cols.size(); c++) {
                uniqueSets.add(new HashSet<>());
            }
            boolean junction = isJunctionTable(table);
            Set<List<Object>> junctionSeen = new HashSet<>();

            for (int r = 0; r < tr.rows().size(); r++) {
                Object[] row = tr.rows().get(r);
                List<Object> fkTuple = junction ? new ArrayList<>() : null;
                for (int c = 0; c < cols.size(); c++) {
                    Column col = cols.get(c);
                    Object val = row[c];
                    String path = table.name() + "." + col.name();
                    if (val == null) {
                        if (Boolean.FALSE.equals(col.nullable()) || Boolean.TRUE.equals(col.primaryKey())) {
                            errors.add("Column '" + path + "' has null at row " + r + ".");
                        }
                        continue;
                    }
                    if (col.type() == ColumnType.VARCHAR && col.length() != null
                            && val.toString().length() > col.length()) {
                        errors.add("Column '" + path + "' exceeds VARCHAR(" + col.length() + ").");
                    }
                    if (col.type() == ColumnType.NUMERIC && col.precision() != null && col.scale() != null) {
                        BigDecimal bd = (BigDecimal) val;
                        BigDecimal limit = BigDecimal.TEN.pow(col.precision() - col.scale());
                        if (bd.scale() > col.scale() || bd.abs().compareTo(limit) >= 0) {
                            errors.add("Column '" + path + "' has NUMERIC value out of range: " + bd);
                        }
                    }
                    if (col.allowedValues() != null && !col.allowedValues().contains(val.toString())) {
                        errors.add("Column '" + path + "' has disallowed value '" + val + "'.");
                    }
                    if ((Boolean.TRUE.equals(col.primaryKey()) || Boolean.TRUE.equals(col.unique()))
                            && !uniqueSets.get(c).add(val)) {
                        errors.add("Column '" + path + "' has duplicate unique value '" + val + "'.");
                    }
                    if (col.foreignKey() != null) {
                        String targetTable = col.foreignKey().split("\\.", -1)[0];
                        int parentCount = rowCounts.getOrDefault(targetTable, 0);
                        int fkId = ((Number) val).intValue();
                        if (fkId < 1 || fkId > parentCount) {
                            errors.add("Column '" + path + "' has invalid FK " + fkId + " for '" + targetTable + "'.");
                        }
                        if (junction) {
                            fkTuple.add(val);
                        }
                    }
                }
                if (junction && !junctionSeen.add(fkTuple)) {
                    errors.add("Junction table '" + table.name() + "' has duplicate FK combination at row " + r + ".");
                }
            }
        }
        return errors;
    }

    /**
     * Batch-inserts all generated rows into PostgreSQL using parameterized INSERTs.
     */
    public void insertAll(JdbcTemplate jdbc, TableStructure schema, GeneratedData data) {
        for (Table table : schema.tables()) {
            TableRows tr = data.tables().get(table.name());
            if (tr == null || tr.rows().isEmpty()) {
                continue;
            }
            String sql = SQLConverter.insertStatement(table);
            int[] argTypes = table.columns().stream().mapToInt(DataGenerator::sqlType).toArray();
            List<Object[]> batchArgs = new ArrayList<>(tr.rows().size());
            for (Object[] row : tr.rows()) {
                Object[] converted = new Object[row.length];
                for (int i = 0; i < row.length; i++) {
                    converted[i] = toJdbcValue(row[i]);
                }
                batchArgs.add(converted);
            }
            jdbc.batchUpdate(sql, batchArgs, argTypes);
        }
    }

    private Map<String, Integer> decideRowCounts(TableStructure schema, Random random, List<String> errors) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Table table : schema.tables()) {
            int count = MIN_RECORDS + random.nextInt(MAX_RECORDS - MIN_RECORDS + 1);
            for (Column col : table.columns()) {
                if (Boolean.TRUE.equals(col.unique()) && !Boolean.TRUE.equals(col.primaryKey())
                        && col.foreignKey() == null) {
                    long cap = columnCapacity(col);
                    if (cap < MIN_RECORDS) {
                        errors.add("Column '" + table.name() + "." + col.name()
                                + "' is unique but can hold only " + cap
                                + " distinct values; each table needs at least " + MIN_RECORDS + " records.");
                    } else {
                        count = (int) Math.min(count, cap);
                    }
                }
            }
            counts.put(table.name(), count);
        }

        // Propagate unique FK (one-to-one) limits until counts stabilize.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Table table : schema.tables()) {
                int current = counts.get(table.name());
                for (Column col : table.columns()) {
                    if (col.foreignKey() != null && Boolean.TRUE.equals(col.unique())) {
                        String parent = col.foreignKey().split("\\.", -1)[0];
                        int updated = Math.min(current, counts.get(parent));
                        if (updated < current) {
                            counts.put(table.name(), updated);
                            current = updated;
                            changed = true;
                        }
                    }
                }
            }
        }
        return counts;
    }

    private long columnCapacity(Column col) {
        if (col.allowedValues() != null) {
            return col.allowedValues().size();
        }
        return switch (col.type()) {
            case BOOLEAN -> 2;
            case VARCHAR -> powCapped(26, col.length() == null ? 0 : col.length());
            case NUMERIC -> powCapped(10, col.precision() == null ? 0 : col.precision());
            default -> Long.MAX_VALUE;
        };
    }

    private static long powCapped(int base, int exp) {
        long res = 1;
        for (int i = 0; i < exp; i++) {
            res *= base;
            if (res >= MAX_RECORDS) {
                return MAX_RECORDS;
            }
        }
        return res;
    }

    private List<Object[]> generateTableRows(
            Table table, int rowCount, Map<String, Integer> counts, Random random, Faker faker, List<String> errors) {
        List<Column> cols = table.columns();
        List<Object[]> rows = new ArrayList<>(rowCount);
        for (int r = 0; r < rowCount; r++) {
            rows.add(new Object[cols.size()]);
        }

        // 1. Primary keys (1..rowCount) and Foreign keys
        boolean junction = isJunctionTable(table);
        if (junction) {
            fillJunctionColumns(table, rows, rowCount, counts, random, errors);
        }

        int earlierDateIdx = findEarlierDateColumnIndex(cols);
        for (int c = 0; c < cols.size(); c++) {
            Column col = cols.get(c);
            if (Boolean.TRUE.equals(col.primaryKey())) {
                for (int r = 0; r < rowCount; r++) {
                    rows.get(r)[c] = r + 1;
                }
            } else if (col.foreignKey() != null) {
                if (!junction) {
                    fillForeignKeyColumn(col, rows, c, rowCount, counts, random);
                }
            } else if (isLaterDateColumn(col, c, earlierDateIdx)) {
                // Filled right after all regular columns so the earlier date exists.
            } else {
                fillRegularColumn(table, col, rows, c, rowCount, random, faker, errors);
            }
        }

        // 2. Best-effort "later" date columns (e.g. return_date after borrow_date)
        for (int c = 0; c < cols.size(); c++) {
            Column col = cols.get(c);
            if (isLaterDateColumn(col, c, earlierDateIdx)) {
                fillLaterDateColumn(col, rows, c, earlierDateIdx, rowCount, random);
            }
        }
        return rows;
    }

    private void fillForeignKeyColumn(
            Column col, List<Object[]> rows, int colIdx, int rowCount, Map<String, Integer> counts, Random random) {
        String parent = col.foreignKey().split("\\.", -1)[0];
        int parentCount = counts.get(parent);
        if (Boolean.TRUE.equals(col.unique())) {
            List<Integer> ids = new ArrayList<>(parentCount);
            for (int i = 1; i <= parentCount; i++) {
                ids.add(i);
            }
            Collections.shuffle(ids, random);
            for (int r = 0; r < rowCount; r++) {
                rows.get(r)[colIdx] = ids.get(r);
            }
        } else {
            boolean nullable = Boolean.TRUE.equals(col.nullable());
            for (int r = 0; r < rowCount; r++) {
                rows.get(r)[colIdx] = (nullable && random.nextDouble() < 0.10)
                        ? null
                        : 1 + random.nextInt(parentCount);
            }
        }
    }

    private void fillJunctionColumns(
            Table table, List<Object[]> rows, int rowCount, Map<String, Integer> counts, Random random,
            List<String> errors) {
        List<Integer> fkIndices = new ArrayList<>();
        List<Integer> parentCounts = new ArrayList<>();
        for (int c = 0; c < table.columns().size(); c++) {
            Column col = table.columns().get(c);
            if (col.foreignKey() != null) {
                fkIndices.add(c);
                parentCounts.add(counts.get(col.foreignKey().split("\\.", -1)[0]));
            }
        }

        Set<List<Integer>> seen = new HashSet<>();
        int attempts = 0;
        int maxAttempts = rowCount * 50;
        while (seen.size() < rowCount && attempts < maxAttempts) {
            attempts++;
            List<Integer> tuple = new ArrayList<>(fkIndices.size());
            for (int pCount : parentCounts) {
                tuple.add(1 + random.nextInt(pCount));
            }
            if (seen.add(tuple)) {
                int r = seen.size() - 1;
                for (int i = 0; i < fkIndices.size(); i++) {
                    rows.get(r)[fkIndices.get(i)] = tuple.get(i);
                }
            }
        }
        if (seen.size() < rowCount) {
            errors.add("Could not generate " + rowCount + " unique foreign-key combinations for junction table '"
                    + table.name() + "'.");
        }
    }

    private void fillRegularColumn(
            Table table, Column col, List<Object[]> rows, int colIdx, int rowCount, Random random, Faker faker,
            List<String> errors) {
        boolean unique = Boolean.TRUE.equals(col.unique());
        boolean nullable = Boolean.TRUE.equals(col.nullable()) && !unique;
        Set<Object> seen = new HashSet<>();

        // Prepare allowed_values so every value appears at least once when rowCount
        // allows.
        List<String> seededAllowed = null;
        if (col.allowedValues() != null) {
            seededAllowed = new ArrayList<>(rowCount);
            List<String> allowed = col.allowedValues();
            for (int r = 0; r < rowCount; r++) {
                seededAllowed.add(r < allowed.size() ? allowed.get(r) : allowed.get(random.nextInt(allowed.size())));
            }
            Collections.shuffle(seededAllowed, random);
        }

        for (int r = 0; r < rowCount; r++) {
            if (nullable && random.nextDouble() < 0.10) {
                rows.get(r)[colIdx] = null;
                continue;
            }
            if (seededAllowed != null) {
                rows.get(r)[colIdx] = seededAllowed.get(r);
                continue;
            }
            Object val = generateUniqueOrRegularValue(table, col, r, unique, seen, random, faker, errors);
            rows.get(r)[colIdx] = val;
        }
    }

    private Object generateUniqueOrRegularValue(
            Table table, Column col, int rowIdx, boolean unique, Set<Object> seen, Random random, Faker faker,
            List<String> errors) {
        if (!unique) {
            return generateValue(table.name(), col, random, faker);
        }
        for (int attempt = 0; attempt < 1000; attempt++) {
            Object candidate = generateValue(table.name(), col, random, faker);
            if (seen.add(candidate)) {
                return candidate;
            }
        }
        if (col.type() == ColumnType.VARCHAR || col.type() == ColumnType.TEXT) {
            String base = String.valueOf(generateValue(table.name(), col, random, faker));
            String suffix = "_" + (rowIdx + 1);
            Integer maxLen = col.type() == ColumnType.VARCHAR ? col.length() : null;
            if (maxLen == null || suffix.length() <= maxLen) {
                String candidate = maxLen == null ? base + suffix
                        : base.substring(0, Math.min(base.length(), maxLen - suffix.length())) + suffix;
                if (seen.add(candidate)) {
                    return candidate;
                }
            }
        }
        errors.add("Could not generate " + MIN_RECORDS + " unique values for '"
                + table.name() + "." + col.name() + "' (" + col.type()
                + (col.length() != null ? "(" + col.length() + ")" : "") + ").");
        return generateValue(table.name(), col, random, faker);
    }

    private Object generateValue(String tableName, Column col, Random random, Faker faker) {
        if (col.type() == ColumnType.BOOLEAN) {
            return random.nextBoolean();
        }
        if (col.type() == ColumnType.DATE || col.type() == ColumnType.TIMESTAMP) {
            return generateDateOrTimestamp(col, random);
        }

        List<String> words = Arrays.asList(col.name().toLowerCase(Locale.ROOT).split("_"));
        if (col.type() == ColumnType.INTEGER || col.type() == ColumnType.BIGINT) {
            return generateWholeNumber(col.type(), words, random);
        }
        if (col.type() == ColumnType.NUMERIC) {
            return generateNumeric(col.precision(), col.scale(), words, random);
        }

        // VARCHAR / TEXT
        String text = generateTextByName(tableName, col, words, random, faker);
        if (col.type() == ColumnType.VARCHAR && col.length() != null) {
            int maxLen = col.length();
            if (maxLen <= 3) {
                return randomLetters(maxLen, random);
            }
            if (text.length() > maxLen) {
                return text.substring(0, maxLen).trim();
            }
        }
        return text;
    }

    private Object generateWholeNumber(ColumnType type, List<String> words, Random random) {
        int val;
        if (words.contains("age")) {
            val = 18 + random.nextInt(63);
        } else if (words.contains("rating") || words.contains("score")) {
            val = 1 + random.nextInt(5);
        } else if (words.contains("year")) {
            int currentYear = LocalDate.now().getYear();
            val = 1990 + random.nextInt(Math.max(1, currentYear - 1990 + 1));
        } else if (hasAny(words, "quantity", "count", "stock", "units")) {
            val = 1 + random.nextInt(50);
        } else if (type == ColumnType.BIGINT) {
            return 1L + random.nextInt(1_000_000);
        } else {
            val = 1 + random.nextInt(10_000);
        }
        return type == ColumnType.BIGINT ? (long) val : val;
    }

    private BigDecimal generateNumeric(Integer precision, Integer scale, List<String> words, Random random) {
        int p = precision == null ? 10 : precision;
        int s = scale == null ? 2 : scale;
        int intDigits = Math.max(0, p - s);
        double cap = Math.pow(10, Math.min(intDigits, 6));
        double max = hasAny(words, "price", "amount", "total", "cost", "fee", "salary", "balance")
                ? Math.min(cap, 10_000.0)
                : Math.min(cap, 1_000.0);
        double raw = intDigits == 0 ? random.nextDouble() * 0.99 : 1.0 + random.nextDouble() * Math.max(0.5, max - 2.0);
        BigDecimal bd = BigDecimal.valueOf(raw).setScale(s, RoundingMode.HALF_UP);
        BigDecimal limit = BigDecimal.TEN.pow(intDigits);
        return bd.compareTo(limit) >= 0 ? limit.subtract(BigDecimal.ONE).setScale(s, RoundingMode.HALF_UP) : bd;
    }

    private String generateTextByName(String tableName, Column col, List<String> words, Random random, Faker faker) {
        String name = col.name().toLowerCase(Locale.ROOT);
        if (words.contains("email"))
            return faker.internet().emailAddress();
        if (hasAny(words, "phone", "mobile"))
            return faker.phoneNumber().cellPhone();
        if (name.contains("first_name"))
            return faker.name().firstName();
        if (name.contains("last_name"))
            return faker.name().lastName();
        if (name.contains("full_name") || words.contains("name")) {
            return PERSON_TABLES.contains(tableName.toLowerCase(Locale.ROOT))
                    ? faker.name().fullName()
                    : faker.commerce().productName();
        }
        if (words.contains("city"))
            return faker.address().city();
        if (words.contains("country"))
            return faker.address().country();
        if (words.contains("state"))
            return faker.address().state();
        if (hasAny(words, "address", "street"))
            return faker.address().streetAddress();
        if (hasAny(words, "zip", "postal"))
            return faker.address().zipCode();
        if (words.contains("company"))
            return faker.company().name();
        if (hasAny(words, "url", "website"))
            return faker.internet().url();
        if (words.contains("username"))
            return faker.credentials().username();
        if (words.contains("title"))
            return faker.book().title();
        if (hasAny(words, "description", "notes", "comment", "summary"))
            return faker.lorem().sentence();
        if (col.type() == ColumnType.TEXT)
            return faker.lorem().sentence();
        return String.join(" ", faker.lorem().words(2 + random.nextInt(3)));
    }

    private Object generateDateOrTimestamp(Column col, Random random) {
        List<String> words = Arrays.asList(col.name().toLowerCase(Locale.ROOT).split("_"));
        LocalDate today = LocalDate.now();
        LocalDate start;
        LocalDate end;
        if (hasAny(words, "birth", "dob")) {
            start = today.minusYears(70);
            end = today.minusYears(18);
        } else if (hasAny(words, "due", "expire", "expiry", "deadline", "scheduled")) {
            start = today.minusDays(30);
            end = today.plusYears(1);
        } else {
            start = today.minusYears(2);
            end = today.plusMonths(6);
        }
        long days = Math.max(1, end.toEpochDay() - start.toEpochDay());
        LocalDate date = start.plusDays(random.nextInt((int) days + 1));
        if (col.type() == ColumnType.DATE) {
            return date;
        }
        return date.atTime(random.nextInt(24), random.nextInt(60), random.nextInt(60));
    }

    private void fillLaterDateColumn(
            Column col, List<Object[]> rows, int colIdx, int earlierIdx, int rowCount, Random random) {
        boolean nullable = Boolean.TRUE.equals(col.nullable()) && !Boolean.TRUE.equals(col.unique());
        for (int r = 0; r < rowCount; r++) {
            if (nullable && random.nextDouble() < 0.25) {
                rows.get(r)[colIdx] = null;
                continue;
            }
            Object earlier = rows.get(r)[earlierIdx];
            if (earlier == null) {
                rows.get(r)[colIdx] = generateDateOrTimestamp(col, random);
                continue;
            }
            int offsetDays = 1 + random.nextInt(60);
            LocalDate baseDate = (earlier instanceof LocalDateTime ldt) ? ldt.toLocalDate() : (LocalDate) earlier;
            LocalDate laterDate = baseDate.plusDays(offsetDays);
            rows.get(r)[colIdx] = col.type() == ColumnType.DATE
                    ? laterDate
                    : laterDate.atTime(random.nextInt(24), random.nextInt(60), random.nextInt(60));
        }
    }

    private int findEarlierDateColumnIndex(List<Column> cols) {
        for (int c = 0; c < cols.size(); c++) {
            Column col = cols.get(c);
            if ((col.type() == ColumnType.DATE || col.type() == ColumnType.TIMESTAMP)
                    && !hasAny(Arrays.asList(col.name().toLowerCase(Locale.ROOT).split("_")), LATER_DATE_WORDS)) {
                return c;
            }
        }
        return -1;
    }

    private boolean isLaterDateColumn(Column col, int colIdx, int earlierDateIdx) {
        if (earlierDateIdx < 0 || colIdx == earlierDateIdx) {
            return false;
        }
        if (col.type() != ColumnType.DATE && col.type() != ColumnType.TIMESTAMP) {
            return false;
        }
        return hasAny(Arrays.asList(col.name().toLowerCase(Locale.ROOT).split("_")), LATER_DATE_WORDS);
    }

    private static boolean isJunctionTable(Table table) {
        int nonPkCount = 0;
        for (Column col : table.columns()) {
            if (Boolean.TRUE.equals(col.primaryKey())) {
                continue;
            }
            if (col.foreignKey() == null) {
                return false;
            }
            nonPkCount++;
        }
        return nonPkCount >= 2;
    }

    private static boolean hasAny(List<String> words, String... targets) {
        for (String t : targets) {
            if (words.contains(t)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAny(List<String> words, List<String> targets) {
        for (String t : targets) {
            if (words.contains(t)) {
                return true;
            }
        }
        return false;
    }

    private static String randomLetters(int len, Random random) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) ('a' + random.nextInt(26)));
        }
        return sb.toString();
    }

    private static Object toJdbcValue(Object val) {
        if (val instanceof LocalDate ld) {
            return Date.valueOf(ld);
        }
        if (val instanceof LocalDateTime ldt) {
            return Timestamp.valueOf(ldt);
        }
        return val;
    }

    private static int sqlType(Column col) {
        return switch (col.type()) {
            case INTEGER -> Types.INTEGER;
            case BIGINT -> Types.BIGINT;
            case VARCHAR -> Types.VARCHAR;
            case TEXT -> Types.VARCHAR;
            case NUMERIC -> Types.NUMERIC;
            case BOOLEAN -> Types.BOOLEAN;
            case DATE -> Types.DATE;
            case TIMESTAMP -> Types.TIMESTAMP;
        };
    }
}
