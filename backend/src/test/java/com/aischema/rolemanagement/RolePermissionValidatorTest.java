package com.aischema.rolemanagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aischema.queryprocessing.SQLValidator;
import com.aischema.queryprocessing.SQLValidator.ValidatedSql;
import com.aischema.rolemanagement.RoleStructure.RoleDefinition;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RolePermissionValidatorTest {

    private final SQLValidator sqlValidator = new SQLValidator();
    private final RolePermissionValidator rpv = new RolePermissionValidator();

    private static Column col(String name, ColumnType type, boolean pk, String fk) {
        return new Column(name, type, null, null, null, pk, !pk, pk, fk, null);
    }

    private static TableStructure librarySchema() {
        Table members = new Table("members", List.of(
                col("member_id", ColumnType.INTEGER, true, null),
                col("full_name", ColumnType.VARCHAR, false, null)));
        Table authors = new Table("authors", List.of(
                col("author_id", ColumnType.INTEGER, true, null),
                col("name", ColumnType.VARCHAR, false, null)));
        Table books = new Table("books", List.of(
                col("book_id", ColumnType.INTEGER, true, null),
                col("title", ColumnType.VARCHAR, false, null)));
        Table bookAuthors = new Table("book_authors", List.of(
                col("book_author_id", ColumnType.INTEGER, true, null),
                col("book_id", ColumnType.INTEGER, false, "books.book_id"),
                col("author_id", ColumnType.INTEGER, false, "authors.author_id")));
        Table loans = new Table("loans", List.of(
                col("loan_id", ColumnType.INTEGER, true, null),
                col("member_id", ColumnType.INTEGER, false, "members.member_id"),
                col("book_id", ColumnType.INTEGER, false, "books.book_id")));
        Table auditLogs = new Table("audit_logs", List.of(
                col("log_id", ColumnType.INTEGER, true, null),
                col("action", ColumnType.TEXT, false, null)));
        return new TableStructure(List.of(members, authors, books, bookAuthors, loans, auditLogs));
    }

    private static RoleDefinition adminRole() {
        return new RoleDefinition("admin", "Admin", "Full access", "ADMIN", true,
                null, null, null,
                List.of("members", "authors", "books", "book_authors", "loans", "audit_logs"), Map.of());
    }

    private static RoleDefinition memberRole() {
        return new RoleDefinition("member", "Member", "Scoped to member 56", "CLIENT", false,
                "members", "member_id", 56L,
                List.of("members", "loans", "books"), Map.of());
    }

    private static RoleDefinition authorRole() {
        return new RoleDefinition("author", "Author", "Scoped to author 3", "CLIENT", false,
                "authors", "author_id", 3L,
                List.of("authors", "book_authors", "books"), Map.of());
    }

    @Test
    void adminHasUnrestrictedAccess() {
        TableStructure schema = librarySchema();
        ValidatedSql base = sqlValidator.validateAndRewrite("SELECT * FROM app_data.members", schema);
        ValidatedSql res = rpv.validatePermissions(base, adminRole(), schema);
        assertEquals(base.executableSql(), res.executableSql());
        assertEquals(base.countSql(), res.countSql());
    }

    @Test
    void memberQueryIsScopedOnOwnTableJoinsAliasesCtesAggregatesAndCountSql() {
        TableStructure schema = librarySchema();
        ValidatedSql join = sqlValidator.validateAndRewrite(
                "SELECT b.title, COUNT(l.loan_id) FROM app_data.loans l JOIN app_data.books b ON l.book_id = b.book_id WHERE l.loan_id > 0 OR 1 = 1 GROUP BY b.title",
                schema);
        ValidatedSql restricted = rpv.validatePermissions(join, memberRole(), schema);

        String exec = restricted.executableSql();
        assertTrue(exec.contains("\"l\".\"member_id\" = 56"));
        assertTrue(exec.contains("(l.loan_id > 0 OR 1 = 1) AND"));
        assertTrue(exec.contains("LIMIT 100"));
        assertTrue(restricted.countSql().contains("\"l\".\"member_id\" = 56"));

        ValidatedSql cte = sqlValidator.validateAndRewrite(
                "WITH my_loans AS (SELECT loan_id, book_id FROM app_data.loans) SELECT COUNT(*) FROM my_loans",
                schema);
        ValidatedSql restrictedCte = rpv.validatePermissions(cte, memberRole(), schema);
        assertTrue(restrictedCte.executableSql().contains("\"loans\".\"member_id\" = 56"));
    }

    @Test
    void authorCanQueryBooksViaBookAuthorsAndCannotQueryDisallowedTables() {
        TableStructure schema = librarySchema();
        ValidatedSql booksQuery = sqlValidator.validateAndRewrite("SELECT title FROM app_data.books", schema);
        ValidatedSql restricted = rpv.validatePermissions(booksQuery, authorRole(), schema);
        assertTrue(restricted.executableSql().contains("IN (SELECT"));
        assertTrue(restricted.executableSql().contains("3"));

        ValidatedSql forbidden = sqlValidator.validateAndRewrite("SELECT * FROM app_data.members", schema);
        AppException ex = assertThrows(AppException.class,
                () -> rpv.validatePermissions(forbidden, authorRole(), schema));
        assertEquals(403, ex.getStatus().value());

        ValidatedSql unlinked = sqlValidator.validateAndRewrite("SELECT * FROM app_data.audit_logs", schema);
        RoleDefinition brokenMember = new RoleDefinition("member", "Member", "Scoped", "CLIENT", false,
                "members", "member_id", 56L, List.of("members", "audit_logs"), Map.of());
        assertThrows(AppException.class, () -> rpv.validatePermissions(unlinked, brokenMember, schema));
    }

    @Test
    void columnRestrictionsRejectSelectStarAndDisallowedColumns() {
        TableStructure schema = librarySchema();
        RoleDefinition limited = new RoleDefinition("staff", "Staff", "Limited cols", "MANAGEMENT", true,
                null, null, null, List.of("members"), Map.of("members", List.of("member_id")));

        ValidatedSql star = sqlValidator.validateAndRewrite("SELECT * FROM app_data.members", schema);
        assertThrows(AppException.class, () -> rpv.validatePermissions(star, limited, schema));

        ValidatedSql badCol = sqlValidator.validateAndRewrite("SELECT full_name FROM app_data.members", schema);
        assertThrows(AppException.class, () -> rpv.validatePermissions(badCol, limited, schema));

        ValidatedSql okCol = sqlValidator.validateAndRewrite("SELECT member_id FROM app_data.members", schema);
        assertTrue(rpv.validatePermissions(okCol, limited, schema).executableSql().contains("member_id"));
    }
}
