package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.CompileResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阶段 4 的端到端执行：{@code STARTS_WITH} 与多值 {@code IN} 在 H2（MySQL 模式）
 * 上真的按预期过滤行。
 *
 * <p>只断言 SQL 形状不够：LIKE 的转义符选错时，SQL 能渲染、参数也对，
 * 但真正跑起来会匹配错行（或库直接报语法错）。
 */
@DisplayName("STARTS_WITH / IN 列表：真实执行")
class StartsWithAndInListTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: org_scope_test
            datasets:
              - name: orders
                source: orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: org_code_path
                    expression: {sql: org_code_path}
                    datatype: String
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private Connection conn;
    private SemanticModel model;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:startsWith" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL";
        conn = DriverManager.getConnection(url, "sa", "");
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE orders (order_id VARCHAR(16) PRIMARY KEY,"
                    + " org_code_path VARCHAR(64) NOT NULL, amount DECIMAL(12,2))");
            st.execute("INSERT INTO orders VALUES"
                    + " ('o1', '/HQ/华东/上海/', 100),"
                    + " ('o2', '/HQ/华东/杭州/', 50),"
                    + " ('o3', '/HQ/华北/北京/', 30),"
                    + " ('o4', '/HQ/50%_区/', 20),"
                    + " ('o5', '/HQ/50XY区/', 10),"
                    + " ('o6', '/HQ/a!b/', 5)");
        }
        model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<org>");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null) {
            conn.close();
        }
    }

    private List<Object> runRevenue(Filter filter) throws Exception {
        return runRevenue(List.of(filter));
    }

    private List<Object> runRevenue(List<Filter> filters) throws Exception {
        var q = new MetricQuery(List.of("revenue"), List.of(), filters,
                TimeGrain.DAY, null);
        CompileResult r = Cairn.compile(model, q, SqlDialect.MYSQL,
                com.liusongbo.cairn.spec.auth.Policies.open(),
                new com.liusongbo.cairn.spec.auth.Principal("u", java.util.Set.of(), java.util.Map.of()));
        assertThat(r).as("编译应成功").isInstanceOf(CompileResult.Compiled.class);
        var c = (CompileResult.Compiled) r;

        try (var ps = conn.prepareStatement(c.sql())) {
            for (int i = 0; i < c.params().size(); i++) {
                ps.setObject(i + 1, c.params().get(i));
            }
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return List.of(rs.getObject(1));
            }
        }
    }

    /** 多条件 AND：既要匹配 IAM 前缀，又要满足策略的行级条件。 */
    private String twoConditions(Filter a, Filter b) throws Exception {
        return totalAsString(runRevenue(List.of(a, b)));
    }

    private static String totalAsString(List<Object> rows) {
        var v = rows.get(0);
        return v == null ? "null" : new java.math.BigDecimal(String.valueOf(v)).stripTrailingZeros().toPlainString();
    }

    @Test
    @DisplayName("前缀 /HQ/华东/ 只命中华东子树（不含华北）")
    void startsWithMatchesSubtree() throws Exception {
        var f = new Filter("orders.org_code_path", Filter.Operator.STARTS_WITH,
                Filter.Value.text("/HQ/华东/"));
        assertThat(totalAsString(runRevenue(f))).isEqualTo("150");
        // 与策略行级条件 AND（比如额外限定到上海）：100
        var extra = new Filter("orders.org_code_path", Filter.Operator.STARTS_WITH,
                Filter.Value.text("/HQ/华东/上海/"));
        assertThat(twoConditions(f, extra)).isEqualTo("100");
    }

    @Test
    @DisplayName("前缀里的 % 与 _ 被转义：/HQ/50%_区/ 只精确匹配那一行")
    void startsWithEscapesWildcardsInExecution() throws Exception {
        var f = new Filter("orders.org_code_path", Filter.Operator.STARTS_WITH,
                Filter.Value.text("/HQ/50%_区/"));
        assertThat(totalAsString(runRevenue(f)))
                .as("未转义时 50%_区 还会匹配到 50XY区（20+10=30），正确结果只有 20")
                .isEqualTo("20");
    }

    @Test
    @DisplayName("前缀里的转义符 ! 本身被正确转义：/HQ/a!b/ 能匹配到")
    void startsWithEscapesEscapeChar() throws Exception {
        var f = new Filter("orders.org_code_path", Filter.Operator.STARTS_WITH,
                Filter.Value.text("/HQ/a!b/"));
        assertThat(totalAsString(runRevenue(f))).isEqualTo("5");
    }

    @Test
    @DisplayName("多前缀列表渲染为 OR：/HQ/华东/ 或 /HQ/华北/ → 180")
    void startsWithMultiValueOr() throws Exception {
        var f = new Filter("orders.org_code_path", Filter.Operator.STARTS_WITH,
                new Filter.Value.List(List.of(
                        Filter.Value.text("/HQ/华东/"),
                        Filter.Value.text("/HQ/华北/"))));
        assertThat(totalAsString(runRevenue(f))).isEqualTo("180");
    }

    @Test
    @DisplayName("IN 多值列表：命中华东与华北两棵子树的精确路径")
    void inList() throws Exception {
        var f = new Filter("orders.org_code_path", Filter.Operator.IN,
                new Filter.Value.List(List.of(
                        Filter.Value.text("/HQ/华东/上海/"),
                        Filter.Value.text("/HQ/华北/北京/"))));
        assertThat(totalAsString(runRevenue(f))).isEqualTo("130");
    }

    @Test
    @DisplayName("NOT_IN 多值列表：排除上海与北京 → 50+20+10+5=85")
    void notInList() throws Exception {
        var f = new Filter("orders.org_code_path", Filter.Operator.NOT_IN,
                new Filter.Value.List(List.of(
                        Filter.Value.text("/HQ/华东/上海/"),
                        Filter.Value.text("/HQ/华北/北京/"))));
        assertThat(totalAsString(runRevenue(f))).isEqualTo("85");
    }
}
