package com.dataapi.datasource.security;

import com.dataapi.common.error.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlTemplateGuardTest {

    @Test
    void acceptsIfTemplateAndRendersStaticAuditSql() {
        String template = """
                SELECT id, status FROM orders
                WHERE 1 = 1
                <if test="status != null">AND status = #{status}</if>
                """;

        SqlTemplateGuard.validate(template);
        String staticSql = SqlTemplateGuard.toStaticSql(template);

        assertThat(staticSql).contains("AND status = 1");
        assertThat(staticSql).doesNotContain("<if");
        assertThat(staticSql).doesNotContain("#{");
    }

    @Test
    void rendersForeachBodyOnceSoInListRemainsParseable() {
        String template = "SELECT id FROM orders WHERE id IN "
                + "<foreach collection=\"ids\" item=\"id\" open=\"(\" close=\")\" separator=\",\">#{id}</foreach>";

        SqlTemplateGuard.validate(template);
        assertThat(SqlTemplateGuard.toStaticSql(template)).isEqualTo("SELECT id FROM orders WHERE id IN (1)");
    }

    @Test
    void acceptsSafeCollectionMethodInTestExpression() {
        SqlTemplateGuard.validate(
                "SELECT * FROM orders <if test=\"ids != null and ids.size() > 0\">WHERE id IN "
                        + "<foreach collection=\"ids\" item=\"id\">#{id}</foreach></if>");
    }

    @Test
    void stripsLeadingConnectorInWhereTag() {
        String template = "SELECT * FROM orders <where>AND status = #{status} AND id > 0</where>";

        assertThat(SqlTemplateGuard.toStaticSql(template))
                .isEqualTo("SELECT * FROM orders WHERE status = 1 AND id > 0");
    }

    @Test
    void rejectsDollarInterpolation() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate("SELECT * FROM t WHERE a = ${a}"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("${}");
    }

    @Test
    void rejectsOgnlStaticMethodAccess() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "<if test=\"@java.lang.Runtime@getRuntime().exec('id')\">x</if>"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsBindTagBecauseItsValueIsUnrestrictedOgnl() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "<bind name=\"x\" value=\"@java.lang.Runtime@getRuntime()\"/>SELECT 1"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("<bind>");
    }

    @Test
    void rejectsUnknownMethodCallInTestExpression() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "<if test=\"runtime.exec('id')\">x</if>"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不允许调用方法");
    }

    @Test
    void rejectsInvalidXml() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "<if test=\"a > 1\">AND b = 2"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsEntityEncodedDollarInterpolationAfterXmlDecoding() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "SELECT * FROM orders WHERE a = &#36;{a}"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("文本中不允许使用 ${}");
    }

    @Test
    void rejectsSqlAndIncludeTagsBecauseStandaloneMyBatisCannotResolveThem() {
        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "<sql id=\"frag\">SELECT 1</sql>SELECT * FROM orders"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不支持的动态 SQL 标签 <sql>");

        assertThatThrownBy(() -> SqlTemplateGuard.validate(
                "SELECT * FROM orders WHERE 1=1 <include refid=\"frag\"/>"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不支持的动态 SQL 标签 <include>");
    }

    @Test
    void rendersEveryChooseBranchForPublishTimeAudit() {
        String template = """
                SELECT * FROM orders WHERE 1 = 1
                <choose>
                  <when test="type == 'paid'">AND status = 'PAID'</when>
                  <otherwise>AND status = 'FREE'</otherwise>
                </choose>
                """;

        SqlTemplateGuard.validate(template);
        List<String> variants = SqlTemplateGuard.toStaticSqlVariants(template);

        assertThat(variants).hasSize(2);
        assertThat(variants).anySatisfy(sql -> assertThat(sql).contains("status = 'PAID'"));
        assertThat(variants).anySatisfy(sql -> assertThat(sql).contains("status = 'FREE'"));
        assertThat(SqlTemplateGuard.toStaticSql(template)).contains("status = 'PAID'").doesNotContain("FREE");
    }
}
