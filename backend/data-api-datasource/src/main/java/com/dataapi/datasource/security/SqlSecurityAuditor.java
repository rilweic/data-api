package com.dataapi.datasource.security;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JSqlParser AST auditor enforcing strict read-only SELECT invariants,
 * exact table / schema.table whitelist checks, system-schema blocking, and dangerous function blocking (ADR-0002).
 */
public class SqlSecurityAuditor {

    private static final Set<String> BLOCKED_FUNCTIONS = Set.of(
            "sleep", "benchmark", "load_file", "sys_exec", "sys_eval"
    );

    private static final Set<String> BLOCKED_SCHEMAS = Set.of(
            "information_schema", "mysql", "performance_schema", "sys"
    );

    private static final Pattern RAW_INTERPOLATION_PATTERN = Pattern.compile("\\$\\{[^}]*}");
    private static final Pattern INTO_OUTFILE_PATTERN = Pattern.compile("(?i)\\binto\\s+(outfile|dumpfile)\\b");

    public void rejectRawInterpolation(String templateSql) {
        if (templateSql != null && RAW_INTERPOLATION_PATTERN.matcher(templateSql).find()) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                    "Raw string interpolation ${...} is forbidden; use precompiled #{...} parameters");
        }
    }

    /**
     * Parses SQL via JSqlParser, verifies single SELECT without dangerous constructs,
     * and validates every physical table against the Datasource allowed_datasets whitelist.
     *
     * @return ordered set of normalized physical table names referenced by this query
     */
    public Set<String> auditAndExtractTables(String sql, Set<String> allowedDatasets) {
        if (sql == null || sql.isBlank()) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION, "SQL must not be blank");
        }
        if (INTO_OUTFILE_PATTERN.matcher(stripComments(sql)).find()) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION, "INTO OUTFILE/DUMPFILE is forbidden");
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(sql);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION, "Failed to parse SQL AST: " + e.getMessage(), e);
        }

        List<Statement> list = statements.getStatements();
        if (list == null || list.size() != 1) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION, "Only a single SELECT statement is permitted");
        }
        Statement stmt = list.get(0);
        if (!(stmt instanceof Select)) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                    "Only read-only SELECT statements are permitted; found: " + stmt.getClass().getSimpleName());
        }

        Set<String> referencedTables = new LinkedHashSet<>();
        TablesNamesFinder<Void> finder = new TablesNamesFinder<>() {
            @Override
            public <S> Void visit(Table table, S context) {
                String schema = table.getSchemaName();
                String tableName = table.getName() != null ? stripQuotes(table.getName()) : null;
                if (schema != null && !schema.isBlank()) {
                    String cleanSchema = stripQuotes(schema);
                    String normalizedSchema = cleanSchema.toLowerCase(Locale.ROOT);
                    if (BLOCKED_SCHEMAS.contains(normalizedSchema)) {
                        throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                                "Access to system schema is forbidden: " + normalizedSchema);
                    }
                    if (cleanSchema.contains(".")) {
                        throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                                "Only schema.table qualifiers are permitted");
                    }
                    if (tableName != null) referencedTables.add(cleanSchema + "." + tableName);
                } else if (tableName != null) {
                    referencedTables.add(tableName);
                }
                return super.visit(table, context);
            }

            @Override
            public <S> Void visit(Function function, S context) {
                if (function.getName() != null
                        && BLOCKED_FUNCTIONS.contains(function.getName().toLowerCase(Locale.ROOT))) {
                    throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                            "Dangerous SQL function is forbidden: " + function.getName());
                }
                return super.visit(function, context);
            }
        };
        finder.getTables(stmt);

        if (referencedTables.isEmpty()) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                    "SELECT must reference at least one whitelisted dataset");
        }

        validateDatasetWhitelist(referencedTables, allowedDatasets);
        return referencedTables;
    }

    /**
     * True when the statement already carries a top-level LIMIT or OFFSET clause.
     * Used to avoid wrapping an already paginated template in a second outer LIMIT.
     */
    public boolean hasTopLevelLimitOrOffset(String sql) {
        try {
            Statement stmt = CCJSqlParserUtil.parse(sql);
            if (stmt instanceof Select select) {
                return select.getLimit() != null || select.getOffset() != null;
            }
            return false;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                    "Failed to parse SQL AST: " + e.getMessage(), e);
        }
    }

    public void validateDatasetWhitelist(Set<String> referencedDatasets, Set<String> allowedDatasets) {
        if (allowedDatasets == null || allowedDatasets.isEmpty()) {
            throw new BusinessException(ErrorCode.DATASET_NOT_ALLOWED,
                    "Datasource has no allowed datasets configured");
        }
        Set<String> lowerAllowed = new LinkedHashSet<>();
        for (String ds : allowedDatasets) {
            lowerAllowed.add(ds.toLowerCase(Locale.ROOT));
        }
        for (String ref : referencedDatasets) {
            if (!lowerAllowed.contains(ref.toLowerCase(Locale.ROOT))) {
                throw new BusinessException(ErrorCode.DATASET_NOT_ALLOWED,
                        "Dataset is outside datasource whitelist: " + ref);
            }
        }
    }

    public static String stripQuotes(String identifier) {
        return identifier.replace("`", "").replace("\"", "").trim();
    }

    /**
     * Removes SQL comments before keyword checks so {@code INTO/**\/OUTFILE} and line-comment
     * variants cannot bypass the regular expression. String literals and quoted identifiers are
     * preserved verbatim, so a {@code '#'} or {@code '--'} inside a value cannot hide a following clause.
     */
    static String stripComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        char quote = 0;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (quote != 0) {
                out.append(c);
                if (c == '\\' && i + 1 < sql.length()) {
                    out.append(sql.charAt(++i));
                } else if (c == quote) {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                        out.append(sql.charAt(++i));
                    } else {
                        quote = 0;
                    }
                }
                i++;
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                out.append(c);
                i++;
                continue;
            }
            if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? sql.length() : end + 2;
                out.append(' ');
                continue;
            }
            if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-'
                    && (i + 2 >= sql.length() || Character.isWhitespace(sql.charAt(i + 2)))) {
                int newline = sql.indexOf('\n', i + 2);
                i = newline < 0 ? sql.length() : newline;
                out.append(' ');
                continue;
            }
            if (c == '#') {
                int newline = sql.indexOf('\n', i + 1);
                i = newline < 0 ? sql.length() : newline;
                out.append(' ');
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
