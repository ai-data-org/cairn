package com.liusongbo.cairn.exec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link QueryRunner}：从计划确定数据源 → 取连接 → 执行 → 返回结果。
 *
 * <h2>为什么用 H2</h2>
 *
 * <p>这里验的不是方言正确性（那是差分测试的事，要真库），
 * 而是**执行流程与结果整形**：数据源怎么从计划里选、截断标记、
 * 列名从哪来、连接有没有关。这些用 H2 足够，而且快、无外部依赖。
 */
@DisplayName("查询执行器")
class QueryRunnerTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: runner_fixture
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private String jdbcUrl;
    private com.liusongbo.cairn.spec.model.SemanticModel model;

    @BeforeEach
    void setUp() throws Exception {
        // 独立的内存库，每个用例互不干扰
        jdbcUrl = "jdbc:h2:mem:runner" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL";
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount DECIMAL(12,2))");
            st.execute("INSERT INTO orders VALUES (1, 100.00), (2, 50.50), (3, 25.00)");
        }
        model = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                new java.io.ByteArrayInputStream(MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "<runner>");
    }

    private QueryRunner runner(DataSourceConfig.PoolSettings pool, SqlExecutor.QueryLimits limits) {
        var cfg = new DataSourceConfig("dw", com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL,
                jdbcUrl, "sa", "", pool);
        // DataSources 默认直连（每次新建连接），不用池 —— 测试里没有并发
        return new QueryRunner(new DataSources(List.of(cfg)), limits);
    }

    /**
     * 执行一条编译好的查询。
     *
     * <p>这里绕开完整编译（那需要方言渲染），直接用计划 + SQL。
     * 计划里的 factDataset 决定连哪个数据源 —— 这是本类被测的核心。
     */
    private QueryRunner.QueryOutcome run(String sql, List<Object> params, SqlExecutor.QueryLimits limits)
            throws Exception {
        var unit = com.liusongbo.cairn.spec.plan.Plan.AggregationUnit.single(
                "orders", List.of(), List.of(), List.of());
        var plan = new com.liusongbo.cairn.spec.plan.Plan(
                List.of(unit), List.of(), false, "DAY");
        return runner(DataSourceConfig.PoolSettings.defaults(), limits)
                .run(model, plan, sql, params);
    }

    @Test
    @DisplayName("执行聚合查询，返回列名与数据行")
    void executes() throws Exception {
        var outcome = run("SELECT SUM(amount) AS revenue FROM orders", List.of(),
                SqlExecutor.QueryLimits.defaults());

        assertThat(outcome.columns()).containsExactly("REVENUE");
        assertThat(outcome.rowCount()).isEqualTo(1);
        assertThat(outcome.truncated()).isFalse();
    }

    @Test
    @DisplayName("参数被正确绑定 —— 不是拼字符串")
    void bindsParameters() throws Exception {
        var outcome = run("SELECT id FROM orders WHERE id = ? ORDER BY id", List.of(2),
                SqlExecutor.QueryLimits.defaults());

        assertThat(outcome.rowCount()).isEqualTo(1);
        assertThat(outcome.rows().get(0).get(0).toString()).isEqualTo("2");
    }

    @Test
    @DisplayName("超过行数上限时 truncated=true —— 静默截断会让调用方以为拿到全量")
    void marksTruncation() throws Exception {
        var outcome = run("SELECT id FROM orders ORDER BY id", List.of(),
                new SqlExecutor.QueryLimits(2, 30));

        assertThat(outcome.truncated()).isTrue();
        assertThat(outcome.rowLimit()).isEqualTo(2);
        assertThat(outcome.rows()).hasSizeLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("行数未达上限时不标记截断")
    void notTruncatedBelowLimit() throws Exception {
        var outcome = run("SELECT id FROM orders ORDER BY id", List.of(),
                new SqlExecutor.QueryLimits(100, 30));

        assertThat(outcome.truncated()).isFalse();
        assertThat(outcome.rowCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("计划引用了未配置的数据源时明确报错，不回落默认")
    void unknownDatasource() {
        var cfg = new DataSourceConfig("other", com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL,
                jdbcUrl, "sa", "", DataSourceConfig.PoolSettings.defaults());
        var runner = new QueryRunner(new DataSources(List.of(cfg)));

        var unit = com.liusongbo.cairn.spec.plan.Plan.AggregationUnit.single(
                "orders", List.of(), List.of(), List.of());
        var plan = new com.liusongbo.cairn.spec.plan.Plan(List.of(unit), List.of(), false, "DAY");

        assertThatThrownBy(() -> runner.run(model, plan, "SELECT 1", List.of()))
                .isInstanceOf(DataSources.UnknownDatasourceException.class);
    }

    @Test
    @DisplayName("SQL 错误原样抛出，由上层决定怎么给用户看")
    void sqlErrorPropagates() {
        assertThatThrownBy(() -> run("SELECT * FROM no_such_table", List.of(),
                SqlExecutor.QueryLimits.defaults()))
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("limits 可读回 —— 服务层用它给调用方展示上限")
    void limitsExposed() {
        var limits = new SqlExecutor.QueryLimits(7, 9);
        assertThat(runner(DataSourceConfig.PoolSettings.defaults(), limits).limits())
                .isEqualTo(limits);
    }
}
