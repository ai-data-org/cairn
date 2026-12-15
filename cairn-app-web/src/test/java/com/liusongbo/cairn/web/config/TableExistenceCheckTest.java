package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布时的表存在性校验。
 *
 * <h2>这组测试守的是什么</h2>
 *
 * <p>{@code source} 拼错时，模型加载、lint、发布**三道都不报错** ——
 * 直到有人真的查询才失败。所以这里逐条钉住：
 *
 * <ul>
 *   <li>表存在 → 通过</li>
 *   <li>表不存在 → 报出 dataset 与 source 原文（要能直接去改）</li>
 *   <li>连接为 null → **跳过**，不是失败（发布不该被「没配库」卡住）</li>
 *   <li>查询元数据出错 → 跳过并说清楚「没验成」，不能假装验过</li>
 * </ul>
 *
 * <p>用 H2 而不是真 MySQL：这里验的是「拼对 SQL 找 information_schema」，
 * 不是方言语义。真库的验证在 cairn-common-exec 的差分测试里。
 */
@DisplayName("发布时表存在性校验")
class TableExistenceCheckTest {

    private Connection conn;

    @BeforeEach
    void setUp() throws Exception {
        // MODE=MySQL 让 H2 的 information_schema 行为接近 MySQL
        conn = DriverManager.getConnection(
                "jdbc:h2:mem:tbl" + System.nanoTime()
                        + ";DB_CLOSE_DELAY=-1;MODE=MySQL", "sa", "");
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE orders (order_id INT PRIMARY KEY, amount DECIMAL(12,2))");
            st.execute("CREATE TABLE customers (customer_id INT PRIMARY KEY)");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    /** 造一个模型。source 由调用方给。 */
    private static com.liusongbo.cairn.spec.model.SemanticModel model(String... sources) throws Exception {
        StringBuilder sb = new StringBuilder("version: \"0.3.0.dev0\"\nname: m\ndatasets:\n");
        for (int i = 0; i < sources.length; i++) {
            sb.append("  - name: ds").append(i).append("\n")
                    .append("    source: ").append(sources[i]).append("\n")
                    .append("    primary_key: [id]\n")
                    .append("    fields:\n")
                    .append("      - name: id\n")
                    .append("        expression: {sql: id}\n");
        }
        return OssieLoader.load(new ByteArrayInputStream(
                sb.toString().getBytes(StandardCharsets.UTF_8)), "<t>");
    }

    @Nested
    @DisplayName("检查结果")
    class Checking {

        @Test
        @DisplayName("表都存在 → 通过")
        void allExist() throws Exception {
            var r = TableExistenceCheck.check(
                    model("orders", "customers"), conn, SqlDialect.MYSQL);

            assertThat(r.skipped()).isFalse();
            assertThat(r.ok()).isTrue();
        }

        @Test
        @DisplayName("表不存在 → 报出 dataset 与 source 原文")
        void missingTable() throws Exception {
            var r = TableExistenceCheck.check(
                    model("orders", "no_such_table"), conn, SqlDialect.MYSQL);

            assertThat(r.skipped()).isFalse();
            assertThat(r.ok()).isFalse();
            assertThat(r.missing()).singleElement().satisfies(m -> {
                assertThat(m.dataset()).isEqualTo("ds1");
                // 必须是原始 source —— 用户要拿它去改模型
                assertThat(m.source()).isEqualTo("no_such_table");
            });
        }

        @Test
        @DisplayName("多个 dataset 指向同一张表时只报一次")
        void dedupesSameSource() throws Exception {
            var r = TableExistenceCheck.check(
                    model("no_such", "no_such"), conn, SqlDialect.MYSQL);

            assertThat(r.missing())
                    .as("同一个 source 查两遍没意义，报一次就够")
                    .hasSize(1);
        }

        @Test
        @DisplayName("多张表缺失时全部列出，不是只报第一张")
        void reportsAll() throws Exception {
            var r = TableExistenceCheck.check(
                    model("nope1", "orders", "nope2"), conn, SqlDialect.MYSQL);

            assertThat(r.missing()).extracting(TableExistenceCheck.MissingTable::source)
                    .containsExactlyInAnyOrder("nope1", "nope2");
        }
    }

    @Nested
    @DisplayName("跳过而不是失败")
    class Skipping {

        @Test
        @DisplayName("连接为 null → 跳过，不是失败")
        void nullConnectionSkips() throws Exception {
            var r = TableExistenceCheck.check(model("orders"), null, SqlDialect.MYSQL);

            assertThat(r.skipped()).isTrue();
            assertThat(r.ok())
                    .as("跳过的结果不该被判成失败 —— 否则没配库时发布就永远失败")
                    .isTrue();
            assertThat(r.reason()).contains("无法校验");
        }

        @Test
        @DisplayName("模型为 null → 通过（没东西可查，不是问题）")
        void nullModelPasses() throws Exception {
            var r = TableExistenceCheck.check(null, conn, SqlDialect.MYSQL);

            assertThat(r.skipped()).isFalse();
            assertThat(r.ok()).isTrue();
        }

        @Test
        @DisplayName("连接已关闭 → 跳过并说「没法确认」，不能假装验过")
        void brokenConnectionSkips() throws Exception {
            conn.close();

            var r = TableExistenceCheck.check(model("orders"), conn, SqlDialect.MYSQL);

            assertThat(r.skipped()).isTrue();
            assertThat(r.reason())
                    .as("必须说清「没验成」，而不是静默通过")
                    .contains("没法确认");
        }
    }

    @Nested
    @DisplayName("source 的三种写法")
    class SourceForms {

        @Test
        @DisplayName("两段式：MySQL 按 库.表 解释")
        void mysqlTwoPart() throws Exception {
            // H2 里建库 PUBLIC 外的 schema 比较麻烦，这里验的是「不因此崩」：
            // 一个不存在的前缀库应该判成「表不存在」，而不是抛异常
            var r = TableExistenceCheck.check(
                    model("wrongdb.orders"), conn, SqlDialect.MYSQL);

            assertThat(r.skipped()).isFalse();
            assertThat(r.ok()).isFalse();
        }

        @Test
        @DisplayName("三段式：库.schema.表")
        void threePart() throws Exception {
            var r = TableExistenceCheck.check(
                    model("somedb.public.no_such"), conn, SqlDialect.MYSQL);

            assertThat(r.skipped()).isFalse();
            assertThat(r.ok()).isFalse();
        }

        @Test
        @DisplayName("单段式：依赖连接的默认库 —— 能查到就算存在")
        void singlePart() throws Exception {
            var r = TableExistenceCheck.check(model("orders"), conn, SqlDialect.MYSQL);

            assertThat(r.ok()).isTrue();
        }
    }
}
