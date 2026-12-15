package com.liusongbo.cairn.spec.emit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 方言测试。
 *
 * <p>时间截断是最容易错的一项：函数名对了但参数顺序反了（Doris 是
 * {@code DATE_TRUNC(expr, 'unit')}，PG 是 {@code DATE_TRUNC('unit', expr)}），
 * 结果可能是**执行成功、粒度错了**。
 */
@DisplayName("SQL 方言")
class SqlDialectTest {

    @Nested
    @DisplayName("标识符引号")
    class Quoting {

        @Test
        @DisplayName("MySQL 与 Doris 用反引号")
        void backtick() {
            assertThat(SqlDialect.MYSQL.quote("amount")).isEqualTo("`amount`");
            assertThat(SqlDialect.DORIS.quote("amount")).isEqualTo("`amount`");
        }

        @Test
        @DisplayName("PostgreSQL 用双引号")
        void doubleQuote() {
            assertThat(SqlDialect.POSTGRESQL.quote("amount")).isEqualTo("\"amount\"");
        }

        @Test
        @DisplayName("标识符里的引号要被转义，否则会逃逸出引用范围")
        void escapesInnerQuote() {
            assertThat(SqlDialect.POSTGRESQL.quote("we\"ird")).isEqualTo("\"we\"\"ird\"");
            assertThat(SqlDialect.MYSQL.quote("we`ird")).isEqualTo("`we``ird`");
        }
    }

    @Nested
    @DisplayName("时间截断 —— 各库参数顺序不同")
    class DateTrunc {

        @Test
        @DisplayName("PostgreSQL: DATE_TRUNC('month', expr)")
        void postgres() {
            assertThat(SqlDialect.POSTGRESQL.dateTrunc("month", "t1.d"))
                    .isEqualTo("DATE_TRUNC('month', t1.d)");
        }

        @Test
        @DisplayName("Doris: DATE_TRUNC(expr, 'month') —— 参数顺序相反")
        void doris() {
            assertThat(SqlDialect.DORIS.dateTrunc("month", "t1.d"))
                    .as("Doris 的时间在前,单位在后。写反了会静默返回错粒度")
                    .isEqualTo("DATE_TRUNC(t1.d, 'month')");
        }

        @Test
        @DisplayName("MySQL 没有 DATE_TRUNC,用 DATE_FORMAT 构造月初")
        void mysql() {
            assertThat(SqlDialect.MYSQL.dateTrunc("month", "t1.d"))
                    .isEqualTo("DATE_FORMAT(t1.d, '%Y-%m-01')");
            assertThat(SqlDialect.MYSQL.dateTrunc("year", "t1.d"))
                    .isEqualTo("DATE_FORMAT(t1.d, '%Y-01-01')");
        }

        @Test
        @DisplayName("不支持的粒度要抛异常,不能静默降级")
        void unsupportedUnitThrows() {
            assertThatThrownBy(() -> SqlDialect.MYSQL.dateTrunc("week", "d"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不支持");
        }
    }

    @Nested
    @DisplayName("方言选择")
    class Selection {

        @Test
        @DisplayName("常见别名都能识别")
        void aliases() {
            assertThat(SqlDialect.of("mysql").name()).isEqualTo("mysql");
            assertThat(SqlDialect.of("PG").name()).isEqualTo("postgresql");
            assertThat(SqlDialect.of("postgres").name()).isEqualTo("postgresql");
            assertThat(SqlDialect.of("Doris").name()).isEqualTo("doris");
        }

        @Test
        @DisplayName("不认识的方言抛异常,不回落成默认方言")
        void unknownThrows() {
            assertThatThrownBy(() -> SqlDialect.of("oracle"))
                    .as("回落成默认方言会把 Oracle 的表当成 MySQL 来引号,静默出错")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不支持");
        }
    }

    @Nested
    @DisplayName("SQL 与参数分离")
    class Parameterization {

        @Test
        @DisplayName("占位符个数必须与参数个数一致")
        void placeholderCountMustMatch() {
            assertThatThrownBy(() -> new RenderedSql("SELECT * FROM t WHERE a = ?", java.util.List.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("占位符");
        }

        @Test
        @DisplayName("debugInline 只用于调试,会把值内联回去")
        void debugInline() {
            var sql = new RenderedSql("SELECT * FROM t WHERE a = ? AND b = ?",
                    java.util.List.of("华东", 42));
            assertThat(sql.debugInline())
                    .isEqualTo("SELECT * FROM t WHERE a = '华东' AND b = 42");
        }

        @Test
        @DisplayName("debugInline 会转义单引号")
        void debugInlineEscapes() {
            var sql = new RenderedSql("SELECT ?", java.util.List.of("O'Brien"));
            assertThat(sql.debugInline()).isEqualTo("SELECT 'O''Brien'");
        }
    }
}
