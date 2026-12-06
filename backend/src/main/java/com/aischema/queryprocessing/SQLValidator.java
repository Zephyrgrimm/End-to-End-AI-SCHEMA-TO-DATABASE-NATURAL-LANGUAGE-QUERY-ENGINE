package com.aischema.queryprocessing;

import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.TimeKeyExpression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.Fetch;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Parses, validates (fail-closed), and rewrites generated SQL queries using JSqlParser. */
@Component
public class SQLValidator {

    public static final int MAX_ROWS = 100;

    public static final Set<String> ALLOWED_FUNCTIONS = Set.of(
            "COUNT", "SUM", "AVG", "MIN", "MAX",
            "LOWER", "UPPER", "CONCAT", "LENGTH", "TRIM", "SUBSTRING",
            "ROUND", "ABS", "CEIL", "FLOOR",
            "COALESCE", "NULLIF",
            "DATE_TRUNC", "EXTRACT", "DATE_PART", "NOW", "AGE", "TO_CHAR", "CURRENT_DATE", "CURRENT_TIMESTAMP");

    /** Holds the validated, row-capped executable SQL and the pre-cap count SQL. */
    public record ValidatedSql(String executableSql, String countSql) {}

    /** Parses, validates, and enforces an outer row limit of 100 on the given SQL. */
    public ValidatedSql validateAndRewrite(String rawSql, TableStructure schema) {
        if (rawSql == null || rawSql.isBlank()) {
            throw invalid("No SQL query was generated.");
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(rawSql);
        } catch (Throwable e) {
            throw invalid("The generated SQL could not be parsed safely.");
        }

        if (statements == null || statements.size() != 1) {
            throw invalid("Only a single SELECT statement is allowed.");
        }

        Statement stmt = statements.get(0);
        if (!(stmt instanceof Select select)) {
            throw invalid("Only SELECT queries are allowed.");
        }

        Set<String> allowedTables = new HashSet<>();
        for (Table t : schema.tables()) {
            allowedTables.add(t.name());
        }

        Set<String> cteNames = new HashSet<>();
        validateSelect(select, allowedTables, cteNames);

        String countBaseSql = select.toString();
        enforceOuterLimit(select);
        String executableSql = select.toString();
        String countSql = "SELECT COUNT(*) FROM (" + countBaseSql + ") AS q";

        return new ValidatedSql(executableSql, countSql);
    }

    private void validateSelect(Select select, Set<String> allowedTables, Set<String> cteNames) {
        Set<String> localCtes = new HashSet<>(cteNames);
        if (select.getWithItemsList() != null) {
            for (WithItem<?> withItem : select.getWithItemsList()) {
                if (!(withItem.getParenthesedStatement() instanceof ParenthesedSelect cteSelect)) {
                    throw invalid("Only SELECT CTEs are allowed.");
                }
                if (withItem.getAlias() != null && withItem.getAlias().getName() != null) {
                    localCtes.add(normalizeIdentifier(withItem.getAlias().getName()));
                }
                validateSelect(cteSelect, allowedTables, localCtes);
            }
        }

        if (select instanceof PlainSelect ps) {
            validatePlainSelect(ps, allowedTables, localCtes);
        } else if (select instanceof SetOperationList sol) {
            if (sol.getSelects() == null || sol.getSelects().isEmpty()) {
                throw invalid("Unsupported set operation query.");
            }
            for (Select branch : sol.getSelects()) {
                validateSelect(branch, allowedTables, localCtes);
            }
            validateOrderBy(sol.getOrderByElements(), allowedTables, localCtes);
        } else if (select instanceof ParenthesedSelect pSelect) {
            if (pSelect.getSelect() == null) {
                throw invalid("Empty parenthesized query.");
            }
            validateSelect(pSelect.getSelect(), allowedTables, localCtes);
            validateOrderBy(pSelect.getOrderByElements(), allowedTables, localCtes);
        } else {
            throw invalid("Unsupported SQL query structure.");
        }
    }

    private void validatePlainSelect(PlainSelect ps, Set<String> allowedTables, Set<String> cteNames) {
        if (ps.getIntoTables() != null && !ps.getIntoTables().isEmpty()) {
            throw invalid("SELECT INTO is not allowed.");
        }
        if (ps.getForMode() != null || ps.getForUpdateTable() != null || ps.getForClause() != null) {
            throw invalid("Row locking clauses (FOR UPDATE / FOR SHARE) are not allowed.");
        }
        if (ps.getTop() != null) {
            throw invalid("TOP clause is not allowed; use LIMIT.");
        }

        if (ps.getFromItem() != null) {
            validateFromItem(ps.getFromItem(), allowedTables, cteNames);
        }
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                if (join.getFromItem() != null) {
                    validateFromItem(join.getFromItem(), allowedTables, cteNames);
                }
                if (join.getOnExpressions() != null) {
                    for (Expression on : join.getOnExpressions()) {
                        validateExpression(on, allowedTables, cteNames);
                    }
                }
            }
        }
        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item.getExpression() != null) {
                    validateExpression(item.getExpression(), allowedTables, cteNames);
                }
            }
        }
        validateExpression(ps.getWhere(), allowedTables, cteNames);
        if (ps.getGroupBy() != null && ps.getGroupBy().getGroupByExpressionList() != null) {
            for (Object expr : ps.getGroupBy().getGroupByExpressionList()) {
                if (expr instanceof Expression e) {
                    validateExpression(e, allowedTables, cteNames);
                }
            }
        }
        validateExpression(ps.getHaving(), allowedTables, cteNames);
        validateExpression(ps.getQualify(), allowedTables, cteNames);
        validateOrderBy(ps.getOrderByElements(), allowedTables, cteNames);
    }

    private void validateFromItem(FromItem fromItem, Set<String> allowedTables, Set<String> cteNames) {
        if (fromItem instanceof net.sf.jsqlparser.schema.Table tbl) {
            validateTable(tbl, allowedTables, cteNames);
        } else if (fromItem instanceof ParenthesedSelect sub) {
            validateSelect(sub, allowedTables, cteNames);
        } else if (fromItem instanceof LateralSubSelect lat) {
            if (lat.getSelect() == null) {
                throw invalid("Unsupported LATERAL clause.");
            }
            validateSelect(lat.getSelect(), allowedTables, cteNames);
        } else if (fromItem instanceof ParenthesedFromItem pfi) {
            if (pfi.getFromItem() != null) {
                validateFromItem(pfi.getFromItem(), allowedTables, cteNames);
            }
            if (pfi.getJoins() != null) {
                for (Join j : pfi.getJoins()) {
                    validateFromItem(j.getFromItem(), allowedTables, cteNames);
                }
            }
        } else {
            throw invalid("Unsupported table source in FROM clause.");
        }
    }

    private void validateTable(net.sf.jsqlparser.schema.Table tbl, Set<String> allowedTables, Set<String> cteNames) {
        String schemaName = tbl.getSchemaName();
        if (schemaName != null) {
            String normalizedSchema = normalizeIdentifier(schemaName);
            if (!"app_data".equals(normalizedSchema)) {
                throw invalid("Access to schema '" + normalizedSchema + "' is not allowed.");
            }
        }

        String rawName = tbl.getName();
        boolean quoted = isQuoted(rawName);
        String name = quoted ? stripQuotes(rawName) : rawName.toLowerCase(Locale.ROOT);

        if (schemaName == null && cteNames.contains(name)) {
            return;
        }
        if (!allowedTables.contains(name)) {
            throw invalid("Table '" + name + "' does not exist in the frozen schema.");
        }
    }

    private void validateOrderBy(List<OrderByElement> orderBy, Set<String> allowedTables, Set<String> cteNames) {
        if (orderBy == null) {
            return;
        }
        for (OrderByElement elem : orderBy) {
            if (elem.getExpression() != null) {
                validateExpression(elem.getExpression(), allowedTables, cteNames);
            }
        }
    }

    private void validateExpression(Expression expr, Set<String> allowedTables, Set<String> cteNames) {
        if (expr == null) {
            return;
        }
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Function function, S context) {
                if (function.getMultipartName() != null && function.getMultipartName().size() > 1) {
                    throw invalid("Schema-qualified function calls are not allowed: " + function.getName());
                }
                String fnName = function.getName() == null ? "" : function.getName().toUpperCase(Locale.ROOT);
                if (!ALLOWED_FUNCTIONS.contains(fnName)) {
                    throw invalid("SQL function '" + function.getName() + "' is not allowed.");
                }
                if (function.getParameters() != null) {
                    function.getParameters().accept(this, context);
                }
                if (function.getNamedParameters() != null) {
                    function.getNamedParameters().accept(this, context);
                }
                return null;
            }

            @Override
            public <S> Void visit(AnalyticExpression aexpr, S context) {
                String fnName = aexpr.getName() == null ? "" : aexpr.getName().toUpperCase(Locale.ROOT);
                if (!ALLOWED_FUNCTIONS.contains(fnName)) {
                    throw invalid("SQL window function '" + aexpr.getName() + "' is not allowed.");
                }
                return super.visit(aexpr, context);
            }

            @Override
            public <S> Void visit(TimeKeyExpression tke, S context) {
                String key = tke.getStringValue() == null ? "" : tke.getStringValue().toUpperCase(Locale.ROOT);
                if (!"CURRENT_DATE".equals(key) && !"CURRENT_TIMESTAMP".equals(key)) {
                    throw invalid("SQL keyword '" + tke.getStringValue() + "' is not allowed.");
                }
                return null;
            }

            @Override
            public <S> Void visit(ExtractExpression eexpr, S context) {
                if (eexpr.getExpression() != null) {
                    eexpr.getExpression().accept(this, context);
                }
                return null;
            }

            @Override
            public <S> Void visit(CastExpression cast, S context) {
                if (cast.getLeftExpression() != null) {
                    cast.getLeftExpression().accept(this, context);
                }
                return null;
            }

            @Override
            public <S> Void visit(IntervalExpression iexpr, S context) {
                if (iexpr.getExpression() != null) {
                    iexpr.getExpression().accept(this, context);
                }
                return null;
            }

            @Override
            public <S> Void visit(Select select, S context) {
                validateSelect(select, allowedTables, cteNames);
                return null;
            }

            @Override
            public <S> Void visit(ParenthesedSelect select, S context) {
                validateSelect(select, allowedTables, cteNames);
                return null;
            }

            @Override
            public <S> Void visit(ExpressionList<?> expressionList, S context) {
                for (Expression e : expressionList) {
                    if (e != null) {
                        e.accept(this, context);
                    }
                }
                return null;
            }
        });
    }

    private void enforceOuterLimit(Select select) {
        if (select instanceof ParenthesedSelect p && p.getLimit() == null && p.getFetch() == null) {
            enforceOuterLimit(p.getSelect());
            return;
        }
        Limit limit = select.getLimit();
        Fetch fetch = select.getFetch();

        if (fetch != null) {
            long capped = MAX_ROWS;
            if (fetch.getExpression() instanceof LongValue lv && lv.getValue() >= 0 && lv.getValue() <= MAX_ROWS) {
                capped = lv.getValue();
            }
            select.setFetch(null);
            select.setLimit(limitOf(capped));
            return;
        }

        if (limit == null) {
            select.setLimit(limitOf(MAX_ROWS));
            return;
        }

        if (limit.isLimitAll() || limit.isLimitNull() || !(limit.getRowCount() instanceof LongValue lv)
                || lv.getValue() < 0 || lv.getValue() > MAX_ROWS) {
            select.setLimit(limitOf(MAX_ROWS));
        }
    }

    private static Limit limitOf(long rows) {
        Limit limit = new Limit();
        limit.setRowCount(new LongValue(rows));
        return limit;
    }

    private static String normalizeIdentifier(String raw) {
        return isQuoted(raw) ? stripQuotes(raw) : raw.toLowerCase(Locale.ROOT);
    }

    private static boolean isQuoted(String raw) {
        return raw != null && raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"");
    }

    private static String stripQuotes(String raw) {
        return raw.substring(1, raw.length() - 1).replace("\"\"", "\"");
    }

    private static AppException invalid(String message) {
        return new AppException(HttpStatus.UNPROCESSABLE_CONTENT, message);
    }
}
