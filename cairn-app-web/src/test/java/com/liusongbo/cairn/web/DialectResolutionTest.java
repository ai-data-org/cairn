package com.liusongbo.cairn.web;

import com.liusongbo.cairn.web.config.CairnProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 数据源方言的解析。
 *
 * <p>这一组存在的理由：之前**无条件默认 postgresql**。配了 MySQL 数据源、
 * 没写 {@code CAIRN_JDBC_DIALECT} 时，生成的 SQL 用双引号包标识符 ——
 * MySQL 把这当成字符串字面量（宽松模式）或直接语法错误。而启动日志
 * 还打印「postgresql」，看不出问题在方言。
 */
@DisplayName("方言解析")
class DialectResolutionTest {

    @Test
    @DisplayName("显式配置优先，且不标记为推断")
    void explicitWins() {
        var r = CairnProperties.resolveDialect("mysql", "jdbc:postgresql://h/db");
        assertThat(r.dialect().name()).isEqualTo("mysql");
        assertThat(r.inferred()).isFalse();
        assertThat(r.error()).isNull();
    }

    @Test
    @DisplayName("从 MySQL URL 推断")
    void inferMysql() {
        var r = CairnProperties.resolveDialect(null,
                "jdbc:mysql://127.0.0.1:3306/db?useSSL=false");
        assertThat(r.dialect().name()).isEqualTo("mysql");
        assertThat(r.inferred()).isTrue();
    }

    @Test
    @DisplayName("从 PostgreSQL URL 推断")
    void inferPostgres() {
        assertThat(CairnProperties.resolveDialect(null, "jdbc:postgresql://h/db").dialect().name())
                .isEqualTo("postgresql");
    }

    @Test
    @DisplayName("从 Doris URL 推断")
    void inferDoris() {
        assertThat(CairnProperties.resolveDialect(null, "jdbc:doris://h:9030/db").dialect().name())
                .isEqualTo("doris");
    }

    @Test
    @DisplayName("URL 大小写不敏感")
    void caseInsensitive() {
        assertThat(CairnProperties.resolveDialect(null, "JDBC:MySQL://h/db").dialect().name())
                .isEqualTo("mysql");
    }

    @Test
    @DisplayName("推断不出来时报错，不猜一个默认值")
    void unknownUrlIsError() {
        var r = CairnProperties.resolveDialect(null, "jdbc:sqlserver://h/db");
        assertThat(r.dialect()).isNull();
        assertThat(r.error()).contains("CAIRN_JDBC_DIALECT");
    }

    @Test
    @DisplayName("显式配了不支持的方言也报错")
    void unsupportedConfigured() {
        var r = CairnProperties.resolveDialect("oracle", "jdbc:mysql://h/db");
        assertThat(r.error()).contains("oracle");
    }

    @Test
    @DisplayName("没配数据源时不报错 —— 方言此时用不到")
    void noUrlIsFine() {
        var r = CairnProperties.resolveDialect(null, null);
        assertThat(r.error()).isNull();
        assertThat(r.dialect()).isNotNull();
    }
}
