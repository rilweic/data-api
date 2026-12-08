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
 * dataset whitelist checks, cross-schema blocking, and dangerous function blocking (ADR-0002).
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
        if (INTO_OUTFILE_PATTERN.matcher(sql).find()) {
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
                if (schema != null && !schema.isBlank()) {
                    String normalizedSchema = stripQuotes(schema).toLowerCase(Locale.ROOT);
                    if (BLOCKED_SCHEMAS.contains(normalizedSchema)) {
                        throw new BusinessException(ErrorCode.SQL_SECURITY_VIOLATION,
                                "Access to system schema is forbidden: " + normalizedSchema);
                    }
                    throw new BusinessException(ErrorCode.DATASET_NOT_ALLOWED,
                            "Cross-database table prefix is forbidden: " + schema + "." + table.getName());
                }
                if (table.getName() != null) {
                    referencedTables.add(stripQuotes(table.getName()));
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
}
