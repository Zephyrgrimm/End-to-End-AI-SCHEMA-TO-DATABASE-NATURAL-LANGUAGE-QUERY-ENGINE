package com.aischema.queryprocessing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aischema.queryprocessing.SQLValidator.ValidatedSql;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SQLValidatorTest {

    private final SQLValidator validator = new SQLValidator();

    private static TableStructure schema() {
        Table books = new Table("books", List.of(
                new Column("book_id", ColumnType.INTEGER, null, null, null, true, false, true, null, null),
                new Column("title", ColumnType.VARCHAR, 255, null, null, false, false, false, null, null),
                new Column("published_date", ColumnType.DATE, null, null, null, false, true, false, null, null),
                new Column("price", ColumnType.NUMERIC, null, 10, 2, false, true, false, null, null)));
        Table loans = new Table("loans", List.of(
                new Column("loan_id", ColumnType.INTEGER, null, null, null, true, false, true, null, null),
                new Column("book_id", ColumnType.INTEGER, null, null, null, false, false, false, "books.book_id", null),
                new Column("loan_date", ColumnType.DATE, null, null, null, false, false, false, null, null)));
        return new TableStructure(List.of(books, loans));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1; DROP TABLE books",
            "SELECT * INTO new_books FROM books",
            "WITH d AS (DELETE FROM books RETURNING *) SELECT * FROM d",
            "SELECT pg_sleep(10)",
            "SELECT app_data.lower('x') FROM books",
            "SELECT nextval('books_seq')",
            "SELECT * FROM books FOR UPDATE",
            "SELECT * FROM pg_catalog.pg_tables",
            "SELECT * FROM information_schema.tables",
            "SELECT * FROM public.books",
            "SELECT * FROM unknown_table",
            "SELECT * FROM books WHERE",
            "INSERT INTO books (book_id, title) VALUES (1, 'a')",
            "SELECT title FROM books WHERE book_id IN (SELECT pg_sleep(1) FROM loans)",
            "SELECT * FROM (SELECT * FROM public.books) sub",
            "VALUES (1, 2)",
            "SELECT TOP 5 title FROM books"
    })
    void rejectsUnsafeOrInvalidQueries(String sql) {
        AppException ex = assertThrows(AppException.class, () -> validator.validateAndRewrite(sql, schema()));
        assertEquals(422, ex.getStatus().value());
    }

    @Test
    void rewritesLimitsAndPreservesSmallLimits() {
        ValidatedSql noLimit = validator.validateAndRewrite("SELECT title FROM books", schema());
        assertTrue(noLimit.executableSql().toUpperCase().contains("LIMIT 100"));
        assertEquals("SELECT COUNT(*) FROM (SELECT title FROM books) AS q", noLimit.countSql());

        ValidatedSql smallLimit = validator.validateAndRewrite("SELECT title FROM books LIMIT 5", schema());
        assertTrue(smallLimit.executableSql().toUpperCase().contains("LIMIT 5"));
        assertTrue(smallLimit.countSql().toUpperCase().contains("LIMIT 5"));

        ValidatedSql hugeLimit = validator.validateAndRewrite("SELECT title FROM books LIMIT 5000", schema());
        assertTrue(hugeLimit.executableSql().toUpperCase().contains("LIMIT 100"));
        assertTrue(hugeLimit.countSql().toUpperCase().contains("LIMIT 5000"));

        ValidatedSql fetchFirst = validator.validateAndRewrite("SELECT title FROM books FETCH FIRST 5000 ROWS ONLY", schema());
        assertTrue(fetchFirst.executableSql().toUpperCase().contains("LIMIT 100"));
        assertTrue(fetchFirst.executableSql().toUpperCase().indexOf("FETCH") == -1);

        ValidatedSql limitAll = validator.validateAndRewrite("SELECT title FROM books LIMIT ALL", schema());
        assertTrue(limitAll.executableSql().toUpperCase().contains("LIMIT 100"));

        ValidatedSql limitNull = validator.validateAndRewrite("SELECT title FROM books LIMIT NULL", schema());
        assertTrue(limitNull.executableSql().toUpperCase().contains("LIMIT 100"));
    }

    @Test
    void allowsValidNestedSubqueriesAndOuterLimitedAggregates() {
        ValidatedSql inSubquery = validator.validateAndRewrite(
                "SELECT title FROM books WHERE book_id IN (SELECT book_id FROM loans)", schema());
        assertTrue(inSubquery.executableSql().toUpperCase().endsWith("LIMIT 100"));

        ValidatedSql derivedTable = validator.validateAndRewrite(
                "SELECT sub.title FROM (SELECT title FROM books) sub", schema());
        assertTrue(derivedTable.executableSql().toUpperCase().endsWith("LIMIT 100"));

        ValidatedSql aggregate = validator.validateAndRewrite(
                "SELECT COUNT(*) AS total FROM books", schema());
        assertEquals("SELECT COUNT(*) AS total FROM books LIMIT 100", aggregate.executableSql());
    }

    @Test
    void allowsValidUnionJoinCteCastsDatesAndTrailingSemicolon() {
        ValidatedSql union = validator.validateAndRewrite(
                "SELECT title FROM books UNION SELECT title FROM app_data.books;", schema());
        assertTrue(union.executableSql().toUpperCase().endsWith("LIMIT 100"));

        ValidatedSql join = validator.validateAndRewrite(
                "SELECT b.title, COUNT(l.loan_id) FROM app_data.books b JOIN loans l ON b.book_id = l.book_id GROUP BY b.title;",
                schema());
        assertTrue(join.executableSql().toUpperCase().endsWith("LIMIT 100"));

        ValidatedSql cte = validator.validateAndRewrite(
                "WITH recent AS (SELECT * FROM books WHERE published_date >= DATE_TRUNC('month', CURRENT_DATE) - INTERVAL '1 month') SELECT title, price::TEXT FROM recent",
                schema());
        assertTrue(cte.executableSql().toUpperCase().contains("LIMIT 100"));

        ValidatedSql comment = validator.validateAndRewrite(
                "SELECT 1 /* ; DROP TABLE books */ FROM books", schema());
        assertTrue(comment.executableSql().toUpperCase().contains("LIMIT 100"));
    }
}
