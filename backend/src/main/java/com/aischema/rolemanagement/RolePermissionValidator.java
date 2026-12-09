package com.aischema.rolemanagement;

import com.aischema.databasecreation.SQLConverter;
import com.aischema.queryprocessing.SQLValidator.ValidatedSql;
import com.aischema.rolemanagement.RoleStructure.RoleDefinition;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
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

/** Enforces table, column, and row-level RBAC permissions on JSqlParser ASTs. */
@Component
public class RolePermissionValidator {

    private record FkEdge(String fromTable, String fromCol, String toTable, String toCol) {}

    private record TableRef(String tableName, String qualifier) {}

    /** Main entry point: validates tables, columns, and applies row restrictions to both executable and count SQL. */
    public ValidatedSql validatePermissions(ValidatedSql validatedSql, RoleDefinition role, TableStructure schema) {
        if (role.unrestricted() && (role.allowedColumns() == null || role.allowedColumns().isEmpty())) {
            return validatedSql;
        }
        String restrictedExec = validatePermissions(validatedSql.executableSql(), role, schema);
        String restrictedCount = rewriteCountSql(validatedSql.countSql(), role, schema);
        return new ValidatedSql(restrictedExec, restrictedCount);
    }

    /** Validates and applies role permissions to a single SQL SELECT string. */
    public String validatePermissions(String sql, RoleDefinition role, TableStructure schema) {
        Select select = parseSelect(sql);
        validateTables(select, role, schema);
        validateColumns(select, role, schema);
        applyRowRestrictions(select, role, schema);
        return select.toString();
    }

    /** Checks whether the selected role can access every real table referenced in the query. */
    public void validateTables(Select select, RoleDefinition role, TableStructure schema) {
        Set<String> allowed = new HashSet<>(role.allowedTables());
        walkSelects(select, new HashSet<>(), (ps, cteNames) -> {
            for (TableRef ref : collectTableRefs(ps, cteNames)) {
                if (!allowed.contains(ref.tableName())) {
                    throw forbidden("Role '" + role.name() + "' is not allowed to access table '" + ref.tableName() + "'.");
                }
            }
        });
    }

    /** Checks whether the selected role can access all requested/referenced columns. */
    public void validateColumns(Select select, RoleDefinition role, TableStructure schema) {
        Map<String, List<String>> colRules = role.allowedColumns();
        if (colRules == null || colRules.isEmpty()) {
            return;
        }
        walkSelects(select, new HashSet<>(), (ps, cteNames) -> {
            List<TableRef> refs = collectTableRefs(ps, cteNames);
            Map<String, String> aliasToTable = new HashMap<>();
            Set<String> restrictedTablesInQuery = new HashSet<>();
            for (TableRef ref : refs) {
                aliasToTable.put(ref.qualifier(), ref.tableName());
                if (colRules.containsKey(ref.tableName())) {
                    restrictedTablesInQuery.add(ref.tableName());
                }
            }
            if (restrictedTablesInQuery.isEmpty()) {
                return;
            }
            if (ps.getSelectItems() != null) {
                for (SelectItem<?> item : ps.getSelectItems()) {
                    Expression expr = item.getExpression();
                    if (expr instanceof AllColumns) {
                        throw forbidden("Role '" + role.name() + "' cannot use SELECT * on restricted tables.");
                    }
                    if (expr instanceof AllTableColumns atc) {
                        String tName = aliasToTable.getOrDefault(
                                normalize(atc.getTable().getName()), normalize(atc.getTable().getName()));
                        if (colRules.containsKey(tName)) {
                            throw forbidden("Role '" + role.name() + "' cannot use " + tName + ".* on restricted table.");
                        }
                    }
                }
            }
            checkColumnsInExpressions(ps, role, aliasToTable, restrictedTablesInQuery, colRules);
        });
    }

    /** Enforces row-level identity restrictions across every table and relationship path in the query. */
    public void applyRowRestrictions(Select select, RoleDefinition role, TableStructure schema) {
        if (role.unrestricted()) {
            return;
        }
        if (role.identityTable() == null || role.identityColumn() == null || role.demoIdentityId() == null) {
            throw forbidden("Role '" + role.name() + "' is missing a verified demo identity.");
        }

        Map<String, List<FkEdge>> graph = buildFkGraph(schema);
        walkSelects(select, new HashSet<>(), (ps, cteNames) -> {
            List<TableRef> refs = collectTableRefs(ps, cteNames);
            if (refs.isEmpty()) {
                return;
            }
            List<Expression> filters = new ArrayList<>();
            for (TableRef ref : refs) {
                filters.add(buildFilterForTable(ref, role, schema, graph));
            }
            Expression combined = filters.get(0);
            for (int i = 1; i < filters.size(); i++) {
                combined = new AndExpression(combined, filters.get(i));
            }
            if (ps.getWhere() != null) {
                ps.setWhere(new AndExpression(
                        new ParenthesedExpressionList<>(ps.getWhere()),
                        new ParenthesedExpressionList<>(combined)));
            } else {
                ps.setWhere(combined);
            }
        });
    }

    private String rewriteCountSql(String countSql, RoleDefinition role, TableStructure schema) {
        Select countSelect = parseSelect(countSql);
        if (!(countSelect instanceof PlainSelect ps)
                || !(ps.getFromItem() instanceof ParenthesedSelect inner)) {
            throw forbidden("Cannot safely enforce permissions on count query.");
        }
        validateTables(inner, role, schema);
        validateColumns(inner, role, schema);
        applyRowRestrictions(inner, role, schema);
        return countSelect.toString();
    }

    private Expression buildFilterForTable(
            TableRef ref, RoleDefinition role, TableStructure schema, Map<String, List<FkEdge>> graph) {
        String idTable = role.identityTable();
        String idCol = role.identityColumn();
        long demoId = role.demoIdentityId();

        if (ref.tableName().equals(idTable)) {
            return equalsColId(ref.qualifier(), idCol, demoId);
        }

        List<FkEdge> path = shortestPath(ref.tableName(), idTable, graph);
        if (path == null || path.isEmpty()) {
            throw forbidden("Role '" + role.name() + "' has no valid relationship path from '"
                    + ref.tableName() + "' to '" + idTable + "'.");
        }

        // Build nested IN (SELECT ...) from the final hop (pointing to identityTable) backwards.
        FkEdge last = path.get(path.size() - 1);
        if (path.size() == 1 && last.toTable().equals(idTable)) {
            return equalsColId(ref.qualifier(), last.fromCol(), demoId);
        }

        String innerCondition = null;
        for (int i = path.size() - 1; i >= 0; i--) {
            FkEdge edge = path.get(i);
            if (i == path.size() - 1 && edge.toTable().equals(idTable)) {
                innerCondition = edge.fromCol() + " = " + demoId;
                continue;
            }
            String alias = "rbac_" + i;
            String where = (innerCondition == null)
                    ? SQLConverter.quote(alias) + "." + SQLConverter.quote(edge.toCol()) + " = " + demoId
                    : SQLConverter.quote(alias) + "." + SQLConverter.quote(edge.toCol()) + " IN (" + innerCondition + ")";
            if (i == path.size() - 2 && path.get(path.size() - 1).toTable().equals(idTable)) {
                where = SQLConverter.quote(alias) + "." + SQLConverter.quote(path.get(path.size() - 1).fromCol()) + " = " + demoId;
            }
            String subSql = "SELECT " + SQLConverter.quote(alias) + "." + SQLConverter.quote(edge.fromCol())
                    + " FROM " + SQLConverter.quote(SQLConverter.SCHEMA_NAME) + "." + SQLConverter.quote(edge.fromTable()) + " " + SQLConverter.quote(alias)
                    + " WHERE " + where;
            if (i == 0) {
                return parseInPredicate(ref.qualifier(), edge.fromCol(), subSql);
            }
            innerCondition = subSql;
        }
        return parseInPredicate(ref.qualifier(), path.get(0).fromCol(), innerCondition);
    }

    private Expression parseInPredicate(String qualifier, String colName, String subSql) {
        try {
            return CCJSqlParserUtil.parseCondExpression(
                    SQLConverter.quote(qualifier) + "." + SQLConverter.quote(colName) + " IN (" + subSql + ")");
        } catch (Exception e) {
            throw forbidden("Failed to apply row-level security filter.");
        }
    }

    private EqualsTo equalsColId(String qualifier, String colName, long id) {
        EqualsTo eq = new EqualsTo();
        net.sf.jsqlparser.schema.Column col = new net.sf.jsqlparser.schema.Column(
                new net.sf.jsqlparser.schema.Table(SQLConverter.quote(qualifier)), SQLConverter.quote(colName));
        eq.setLeftExpression(col);
        eq.setRightExpression(new LongValue(id));
        return eq;
    }

    /** Returns all tables reachable from startTable via foreign-key edges in schema. */
    static Set<String> reachableTables(TableStructure schema, String startTable) {
        Map<String, List<FkEdge>> graph = buildFkGraph(schema);
        Set<String> visited = new java.util.LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        visited.add(startTable);
        queue.add(startTable);
        while (!queue.isEmpty()) {
            for (FkEdge edge : graph.getOrDefault(queue.poll(), List.of())) {
                if (visited.add(edge.toTable())) {
                    queue.add(edge.toTable());
                }
            }
        }
        return visited;
    }

    private List<FkEdge> shortestPath(String start, String target, Map<String, List<FkEdge>> graph) {
        Queue<List<FkEdge>> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        visited.add(start);
        for (FkEdge e : graph.getOrDefault(start, List.of())) {
            List<FkEdge> init = new ArrayList<>();
            init.add(e);
            if (e.toTable().equals(target)) {
                return init;
            }
            if (visited.add(e.toTable())) {
                queue.add(init);
            }
        }
        while (!queue.isEmpty()) {
            List<FkEdge> path = queue.poll();
            String last = path.get(path.size() - 1).toTable();
            for (FkEdge next : graph.getOrDefault(last, List.of())) {
                List<FkEdge> extended = new ArrayList<>(path);
                extended.add(next);
                if (next.toTable().equals(target)) {
                    return extended;
                }
                if (visited.add(next.toTable())) {
                    queue.add(extended);
                }
            }
        }
        return null;
    }

    private static Map<String, List<FkEdge>> buildFkGraph(TableStructure schema) {
        Map<String, List<FkEdge>> graph = new HashMap<>();
        for (Table t : schema.tables()) {
            for (Column c : t.columns()) {
                if (c.foreignKey() != null) {
                    String[] parts = c.foreignKey().split("\\.", -1);
                    String parent = parts[0];
                    String parentCol = parts[1];
                    graph.computeIfAbsent(t.name(), k -> new ArrayList<>())
                            .add(new FkEdge(t.name(), c.name(), parent, parentCol));
                    if (t.primaryKey() != null) {
                        graph.computeIfAbsent(parent, k -> new ArrayList<>())
                                .add(new FkEdge(parent, parentCol, t.name(), c.name()));
                    }
                }
            }
        }
        return graph;
    }

    private void checkColumnsInExpressions(
            PlainSelect ps,
            RoleDefinition role,
            Map<String, String> aliasToTable,
            Set<String> restrictedTables,
            Map<String, List<String>> colRules) {
        ExpressionVisitorAdapter<Void> checker = new ExpressionVisitorAdapter<>() {
            @Override
            public <S> Void visit(net.sf.jsqlparser.schema.Column col, S context) {
                String colName = normalize(col.getColumnName());
                if (col.getTable() != null && col.getTable().getName() != null) {
                    String qual = normalize(col.getTable().getName());
                    String tName = aliasToTable.getOrDefault(qual, qual);
                    List<String> allowed = colRules.get(tName);
                    if (allowed != null && !allowed.contains(colName)) {
                        throw forbidden("Role '" + role.name() + "' cannot access column '" + tName + "." + colName + "'.");
                    }
                } else if (restrictedTables.size() == 1) {
                    String onlyTbl = restrictedTables.iterator().next();
                    List<String> allowed = colRules.get(onlyTbl);
                    if (allowed != null && !allowed.contains(colName)) {
                        throw forbidden("Role '" + role.name() + "' cannot access column '" + onlyTbl + "." + colName + "'.");
                    }
                }
                return null;
            }
        };

        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item.getExpression() != null) item.getExpression().accept(checker);
            }
        }
        if (ps.getWhere() != null) ps.getWhere().accept(checker);
        if (ps.getHaving() != null) ps.getHaving().accept(checker);
        if (ps.getOrderByElements() != null) {
            for (OrderByElement o : ps.getOrderByElements()) {
                if (o.getExpression() != null) o.getExpression().accept(checker);
            }
        }
    }

    @FunctionalInterface
    private interface PlainSelectConsumer {
        void accept(PlainSelect ps, Set<String> cteNames);
    }

    private void walkSelects(Select select, Set<String> outerCtes, PlainSelectConsumer consumer) {
        Set<String> ctes = new HashSet<>(outerCtes);
        if (select.getWithItemsList() != null) {
            for (WithItem<?> wi : select.getWithItemsList()) {
                if (wi.getAlias() != null && wi.getAlias().getName() != null) {
                    ctes.add(normalize(wi.getAlias().getName()));
                }
                if (wi.getParenthesedStatement() instanceof ParenthesedSelect cteSel) {
                    walkSelects(cteSel, ctes, consumer);
                }
            }
        }

        if (select instanceof PlainSelect ps) {
            if (ps.getFromItem() != null) walkFromItem(ps.getFromItem(), ctes, consumer);
            if (ps.getJoins() != null) {
                for (Join j : ps.getJoins()) {
                    if (j.getFromItem() != null) walkFromItem(j.getFromItem(), ctes, consumer);
                    if (j.getOnExpressions() != null) {
                        for (Expression on : j.getOnExpressions()) walkExprSubqueries(on, ctes, consumer);
                    }
                }
            }
            if (ps.getSelectItems() != null) {
                for (SelectItem<?> item : ps.getSelectItems()) {
                    if (item.getExpression() != null) walkExprSubqueries(item.getExpression(), ctes, consumer);
                }
            }
            walkExprSubqueries(ps.getWhere(), ctes, consumer);
            walkExprSubqueries(ps.getHaving(), ctes, consumer);
            walkExprSubqueries(ps.getQualify(), ctes, consumer);
            consumer.accept(ps, ctes);
        } else if (select instanceof SetOperationList sol) {
            for (Select branch : sol.getSelects()) {
                walkSelects(branch, ctes, consumer);
            }
        } else if (select instanceof ParenthesedSelect pSel && pSel.getSelect() != null) {
            walkSelects(pSel.getSelect(), ctes, consumer);
        }
    }

    private void walkFromItem(FromItem fromItem, Set<String> ctes, PlainSelectConsumer consumer) {
        if (fromItem instanceof ParenthesedSelect sub) {
            walkSelects(sub, ctes, consumer);
        } else if (fromItem instanceof LateralSubSelect lat && lat.getSelect() != null) {
            walkSelects(lat.getSelect(), ctes, consumer);
        } else if (fromItem instanceof ParenthesedFromItem pfi) {
            if (pfi.getFromItem() != null) walkFromItem(pfi.getFromItem(), ctes, consumer);
            if (pfi.getJoins() != null) {
                for (Join j : pfi.getJoins()) walkFromItem(j.getFromItem(), ctes, consumer);
            }
        }
    }

    private void walkExprSubqueries(Expression expr, Set<String> ctes, PlainSelectConsumer consumer) {
        if (expr == null) {
            return;
        }
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Select select, S context) {
                walkSelects(select, ctes, consumer);
                return null;
            }

            @Override
            public <S> Void visit(ParenthesedSelect select, S context) {
                walkSelects(select, ctes, consumer);
                return null;
            }

            @Override
            public <S> Void visit(ExpressionList<?> list, S context) {
                for (Expression e : list) {
                    if (e != null) e.accept(this, context);
                }
                return null;
            }
        });
    }

    private List<TableRef> collectTableRefs(PlainSelect ps, Set<String> cteNames) {
        List<TableRef> refs = new ArrayList<>();
        collectFromItem(ps.getFromItem(), cteNames, refs);
        if (ps.getJoins() != null) {
            for (Join j : ps.getJoins()) {
                collectFromItem(j.getFromItem(), cteNames, refs);
            }
        }
        return refs;
    }

    private void collectFromItem(FromItem fi, Set<String> cteNames, List<TableRef> refs) {
        if (fi instanceof net.sf.jsqlparser.schema.Table tbl) {
            String tName = normalize(tbl.getName());
            if (tbl.getSchemaName() == null && cteNames.contains(tName)) {
                return;
            }
            String qual = (tbl.getAlias() != null && tbl.getAlias().getName() != null)
                    ? normalize(tbl.getAlias().getName())
                    : tName;
            refs.add(new TableRef(tName, qual));
        } else if (fi instanceof ParenthesedFromItem pfi) {
            collectFromItem(pfi.getFromItem(), cteNames, refs);
            if (pfi.getJoins() != null) {
                for (Join j : pfi.getJoins()) collectFromItem(j.getFromItem(), cteNames, refs);
            }
        }
    }

    private static Select parseSelect(String sql) {
        try {
            Statement stmt = CCJSqlParserUtil.parse(sql);
            if (stmt instanceof Select s) {
                return s;
            }
        } catch (Throwable ignored) {
        }
        throw forbidden("Only SELECT queries are allowed.");
    }

    private static String normalize(String raw) {
        if (raw == null) return "";
        if (raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            return raw.substring(1, raw.length() - 1).replace("\"\"", "\"");
        }
        return raw.toLowerCase(Locale.ROOT);
    }

    private static AppException forbidden(String msg) {
        return new AppException(HttpStatus.FORBIDDEN, msg);
    }
}
