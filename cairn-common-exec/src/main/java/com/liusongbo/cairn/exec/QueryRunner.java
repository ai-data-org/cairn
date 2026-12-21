package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.model.SemanticModel;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * 「编译并执行」的一次完整往返。
 *
 * <h2>它比 SqlExecutor 多做了什么</h2>
 *
 * <p>{@link SqlExecutor} 只会跑一段给定的 SQL。这个类负责：
 * <ol>
 *   <li>从**计划**里判断该连哪个数据源（不是从 SQL 文本猜）</li>
 *   <li>取连接、执行、关连接 —— 连接泄漏在这里收口</li>
 *   <li>把结果与上传统一成一种形态</li>
 * </ol>
 *
 * <h2>为什么数据源来自计划而不是 SQL</h2>
 *
 * <p>从 SQL 文本里解析表名再反推库，等于重新做一遍解析，
 * 而那个解析的结论可能与编译器的不同 —— 那种分歧会静默连错库。
 *
 * <p>计划里已经有 dataset 名，dataset 的 {@code source} 前缀就是数据源，
 * 这是编译期就确定的信息，不需要猜。
 */
public final class QueryRunner {

    private final DataSources sources;
    private final SqlExecutor.QueryLimits limits;

    public QueryRunner(DataSources sources, SqlExecutor.QueryLimits limits) {
        this.sources = sources;
        this.limits = limits == null ? SqlExecutor.QueryLimits.defaults() : limits;
    }

    public QueryRunner(DataSources sources) {
        this(sources, SqlExecutor.QueryLimits.defaults());
    }

    /**
     * 一次执行的结果。
     *
     * @param columns   列名，按 SELECT 顺序
     * @param rows      数据行
     * @param truncated 是否因为行数上限被截断。
     *                  **必须显式告知** —— 静默截断会让调用方以为拿到全量（ADR-0008）
     * @param rowLimit  上限值，仅在 truncated 为 true 时有意义
     * @param elapsedMs 耗时
     */
    public record QueryOutcome(
            List<String> columns,
            List<List<Object>> rows,
            boolean truncated,
            int rowLimit,
            long elapsedMs
    ) {
        public QueryOutcome {
            columns = columns == null ? List.of() : List.copyOf(columns);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }

        public int rowCount() {
            return rows.size();
        }
    }

    /**
     * 执行。
     *
     * @param model     语义模型（用来把 dataset 名映射到数据源）
     * @param plan      编译产出的计划
     * @param sql       编译产出的 SQL
     * @param params    绑定参数
     * @throws DataSources.UnknownDatasourceException 模型引用了未配置的数据源
     */
    public QueryOutcome run(SemanticModel model, com.liusongbo.cairn.spec.plan.Plan plan,
                            String sql, List<Object> params) throws SQLException {
        String datasource = datasourceFor(model, plan);
        long start = System.nanoTime();

        // try-with-resources：连接一定关。没有它的话，一次异常就漏一个连接。
        try (Connection conn = sources.connect(datasource)) {
            List<SqlExecutor.Row> raw = SqlExecutor.query(conn, sql, params, limits);

            // 截断判断：SqlExecutor 会多取一行，所以行数等于上限时
            // 说明可能还有更多。这里用「等于上限」而非「大于上限」，
            // 因为多取的那行已经被它丢掉了。
            boolean truncated = limits.maxRows() > 0 && raw.size() >= limits.maxRows();

            List<String> columns = columnNames(conn, sql, params);
            List<List<Object>> rows = raw.stream()
                    .map(SqlExecutor.Row::values)
                    .toList();

            return new QueryOutcome(columns, rows, truncated,
                    limits.maxRows(), (System.nanoTime() - start) / 1_000_000);
        }
    }

    /** 从计划里找出唯一的数据源。多个时拒绝 —— 跨库 join 不在支持范围。 */
    static String datasourceFor(SemanticModel model, com.liusongbo.cairn.spec.plan.Plan plan) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (var unit : plan.units()) {
            if (unit.factDataset() == null) {
                continue;
            }
            var ds = model.dataset(unit.factDataset()).orElse(null);
            if (ds != null) {
                names.add(DataSourceConfig.datasourceOf(ds.source()));
            }
        }
        if (names.isEmpty()) {
            throw new IllegalStateException("计划里没有可执行的数据集");
        }
        if (names.size() > 1) {
            // 跨库 join：两个事实表在不同的库里，SQL 根本无法在单个连接上执行。
            // 明确拒绝，而不是随便挑一个 —— 挑错了会连到错的库，
            // 而报错信息会误导人去查表名问题。
            throw new IllegalStateException(
                    "查询涉及多个数据源 " + names + "，跨库查询不在支持范围");
        }
        return names.iterator().next();
    }

    /**
     * 取列名。
     *
     * <p>执行一次「只取一行」的探针。比解析 SQL 文本可靠 ——
     * 别名、表达式列的命名规则由数据库决定，自己解析会与数据库不一致。
     */
    private List<String> columnNames(Connection conn, String sql, List<Object> params)
            throws SQLException {
        List<SqlExecutor.Row> ignored = List.of();
        try (var ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            ps.setMaxRows(1);
            try (var rs = ps.executeQuery()) {
                var meta = rs.getMetaData();
                List<String> cols = new java.util.ArrayList<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    cols.add(meta.getColumnLabel(i));
                }
                return List.copyOf(cols);
            }
        }
    }

    public SqlExecutor.QueryLimits limits() {
        return limits;
    }

    /** 这个执行器使用的数据源表（可能是可热替换的包装）。 */
    public DataSources sources() {
        return sources;
    }

    /**
     * 当前是否没有任何可用的数据源。
     *
     * <p>数据源表可能被 {@link SwappableDataSources} 热替换，所以每次都要
     * 问当前的表，不能在构造时缓存结果。
     */
    public boolean isEmpty() {
        return sources.isEmpty();
    }
}
