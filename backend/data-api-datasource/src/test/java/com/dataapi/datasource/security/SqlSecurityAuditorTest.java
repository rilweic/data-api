package com.dataapi.datasource.security;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlSecurityAuditorTest {

    private final SqlSecurityAuditor auditor = new SqlSecurityAuditor();

    @Test
    void allowsWhitelistedSelectAndExtractsTables() {
        Set<String> tables = auditor.auditAndExtractTables(
                "SELECT o.id, c.name FROM orders o JOIN customers c ON o.customer_id = c.id WHERE o.status = ?",
                Set.of("orders", "customers"));
        assertThat(tables).containsExactlyInAnyOrder("orders", "customers");
    }

    @Test
    void rejectsNonWhitelistedTable() {
        assertThatThrownBy(() -> auditor.auditAndExtractTables(
                "SELECT * FROM secret_payroll", Set.of("orders")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.DATASET_NOT_ALLOWED);
    }

    @Test
    void allowsExactWhitelistedCrossSchemaJoinOnSameDatasource() {
        Set<String> tables = auditor.auditAndExtractTables(
                "SELECT o.id, c.name FROM sales.orders o JOIN crm.customers c ON o.customer_id = c.id",
                Set.of("sales.orders", "crm.customers"));
        assertThat(tables).containsExactlyInAnyOrder("sales.orders", "crm.customers");
    }

    @Test
    void rejectsQualifiedTableWithoutExactQualifiedGrant() {
        assertThatThrownBy(() -> auditor.auditAndExtractTables(
                "SELECT * FROM other_db.orders", Set.of("orders", "sales.orders")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.DATASET_NOT_ALLOWED);
    }

    @Test
    void rejectsDmlAndDangerousFunctions() {
        assertThatThrownBy(() -> auditor.auditAndExtractTables(
                "DELETE FROM orders WHERE id = 1", Set.of("orders")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.SQL_SECURITY_VIOLATION);

        assertThatThrownBy(() -> auditor.auditAndExtractTables(
                "SELECT SLEEP(10) FROM orders", Set.of("orders")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.SQL_SECURITY_VIOLATION);
    }

    @Test
    void rejectsRawInterpolation() {
        assertThatThrownBy(() -> auditor.rejectRawInterpolation("SELECT * FROM orders ORDER BY ${sortCol}"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.SQL_SECURITY_VIOLATION);
    }

    @Test
    void rejectsIntoOutfileVariants() {
        for (String sql : new String[]{
                "SELECT * FROM orders INTO OUTFILE '/tmp/x'",
                "SELECT * FROM orders INTO/**/OUTFILE '/tmp/x'",
                "SELECT * FROM orders INTO\nOUTFILE '/tmp/x'",
                "SELECT * FROM orders INTO /* hidden */ DUMPFILE '/tmp/x'",
                "SELECT '#' AS marker FROM orders INTO OUTFILE '/tmp/x'",
                "SELECT '--' AS marker FROM orders INTO OUTFILE '/tmp/x'"}) {
            assertThatThrownBy(() -> auditor.auditAndExtractTables(sql, Set.of("orders")))
                    .as(sql)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.SQL_SECURITY_VIOLATION);
        }
    }

    @Test
    void detectsOnlyTopLevelLimitOrOffset() {
        assertThat(auditor.hasTopLevelLimitOrOffset("SELECT * FROM orders LIMIT 10")).isTrue();
        assertThat(auditor.hasTopLevelLimitOrOffset("SELECT * FROM orders LIMIT 2 OFFSET 5")).isTrue();

        assertThat(auditor.hasTopLevelLimitOrOffset(
                "SELECT * FROM (SELECT * FROM orders LIMIT 5) t")).isFalse();
        assertThat(auditor.hasTopLevelLimitOrOffset(
                "SELECT * FROM orders WHERE note = ' limit '")).isFalse();
    }
}
