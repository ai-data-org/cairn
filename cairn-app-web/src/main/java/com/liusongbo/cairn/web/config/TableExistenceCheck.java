package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.SemanticModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 校验模型里每张 {@code source} 指向的物理表**真实存在**。
 *
 * <h2>补的是什么缺口</h2>
 *
 * <p>{@code source} 是原样拼进 SQL 的全限定名（{@code cairn_retail.orders}）。
 * 它拼错时：
 *
 * <ul>
 *   <li>模型加载**不报错** —— 加载是纯文本解析，不连库</li>
 *   <li>{@code lint} **不报错** —— 它检查的是关系基数、概念归属这类结构问题</li>
 *   <li>发布**不报错** —— 之前只校验文档能解析</li>
 *   <li>直到有人真的查询才失败，报一个 SQL 层的 "table doesn't exist"</li>
 * </ul>
 *
 * <p>这就是「看起来发布成功、实际一张表都查不了」的状态。发布前查一次，
 * 能让它在**发布这一刻**暴露。
 *
 * <h2>为什么不放进 lint</h2>
 *
 * <p>{@code lint} 是纯静态的：CI 里没起库也能跑，CLI 里不配数据源也能用。
 * 让它连库会毁掉这个性质。所以这是**发布时**的检查，不是 lint 的一部分。
 *
 * <h2>连不上库时不算失败</h2>
 *
 * <p>没配数据源、或库暂时不可达时，返回 {@code skipped=true} **而不是报错**。
 * 理由：发布本身不需要数据库，它只是写配置库。把「连不上」当成「校验失败」
 * 会把一次正常发布卡死在一个跟发布无关的问题上。
 *
 * <p>但**要说清楚「没校验」**，不能让用户以为校验过了 ——
 * 这正是这个项目一直在防的「看起来正常、实际没验」。
 */
public final class TableExistenceCheck {

    private static final Logger log = LoggerFactory.getLogger(TableExistenceCheck.class);

    private TableExistenceCheck() {
    }

    /**
     * 检查结果。
     *
     * @param skipped  是否跳过了检查（没数据源 / 连不上）
     * @param reason   跳过或失败的原因。给人看的
     * @param missing  不存在的表（{@code source} 原文 + 它属于哪个 dataset）
     */
    public record Result(
            boolean skipped,
            String reason,
            List<MissingTable> missing
    ) {
        public Result {
            missing = missing == null ? List.of() : List.copyOf(missing);
        }

        public boolean ok() {
            return missing.isEmpty();
        }

        /** 跳过时的空结果。 */
        public static Result skip(String reason) {
            return new Result(true, reason, List.of());
        }

        public static Result pass() {
            return new Result(false, null, List.of());
        }
    }

    /** 一张查不到的表。 */
    public record MissingTable(String dataset, String source) {
    }

    /**
     * 执行检查。
     *
     * @param model    模型
     * @param conn     **由调用方提供的连接**。为 null 时跳过。
     *                 <p>不在这里自己建连接：连接参数归服务层管（ADR-0008 的
     *                 反面 —— 凭据只在服务端配置），这个类不该知道 URL 与密码。
     * @param dialect  方言。决定怎么拼 information_schema 查询
     */
    public static Result check(SemanticModel model, Connection conn, SqlDialect dialect) {
        if (model == null) {
            return Result.pass();
        }
        return checkDatasets(model.datasets().values(), conn, dialect);
    }

    /**
     * 只校验给定的一批 dataset。
     *
     * <p>分批的理由：模型可以跨多个数据源（{@code dw.orders} 与
     * {@code crm.customers} 是两张库里的表）。一张连接只能验它连着的那个库，
     * 拿 A 库的连接去验 B 库的表，会把存在的表报成「不存在」——
     * 那会拦下一次本来没问题的发布。
     */
    public static Result checkDatasets(java.util.Collection<Dataset> datasets,
                                       Connection conn, SqlDialect dialect) {
        if (conn == null) {
            return Result.skip("没有可用的业务库连接，无法校验表是否存在");
        }
        if (datasets == null || datasets.isEmpty()) {
            return Result.pass();
        }
        List<MissingTable> missing = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (Dataset ds : datasets) {
            String source = ds.source();
            if (!seen.add(source)) {
                // 多个 dataset 指向同一张表：只查一次
                continue;
            }
            try {
                if (!exists(conn, source, dialect)) {
                    missing.add(new MissingTable(ds.name(), source));
                }
            } catch (SQLException e) {
                // 查询本身失败（权限不足、information_schema 不可读）——
                // 不能判「表不存在」，但也不能假装验过了。
                log.warn("校验表「{}」时出错：{}", source, e.getMessage());
                return Result.skip("查询元数据失败：" + e.getMessage()
                        + "（这不代表表不存在，只代表没法确认）");
            }
        }
        return new Result(false, null, missing);
    }

    /**
     * 一张表是否存在。
     *
     * <p>{@code source} 有三种写法，按方言解释：
     * <ul>
     *   <li>{@code db.table} —— MySQL 用 {库, 表}</li>
     *   <li>{@code db.schema.table} —— PG 用 {库, schema, 表}；
     *       注意 PG 的 information_schema 是按当前连接的库查的，
     *       所以第一段（库名）其实**无法跨库验证**</li>
     *   <li>{@code table} —— 依赖连接的默认库/schema</li>
     * </ul>
     */
    private static boolean exists(Connection conn, String source, SqlDialect dialect)
            throws SQLException {
        String[] parts = source.split("\\.");
        String catalog = null;
        String schema = null;
        String table;

        if (parts.length >= 3) {
            // db.schema.table
            catalog = parts[0];
            schema = parts[1];
            table = parts[2];
        } else if (parts.length == 2) {
            if (dialect == SqlDialect.POSTGRESQL) {
                // PG 两段是 schema.table（库由连接决定）
                schema = parts[0];
                table = parts[1];
            } else {
                // MySQL / Doris 两段是 db.table
                catalog = parts[0];
                table = parts[1];
            }
        } else {
            table = parts[0];
        }

        /*
         * 为什么在 Java 侧比大小写，而不是靠 SQL。
         *
         * 实测：
         *   - MySQL 的 information_schema 比对**取决于** lower_case_table_names；
         *     在 Linux 默认配置下表名是大小写敏感的，而 macOS 上不敏感
         *   - H2 一律大小写敏感（表名存成大写 ORDERS）
         *
         * 靠 SQL 的比对策略会让「同一份模型在开发机和 CI 上结论不同」——
         * 那是最难查的一类问题。所以这里用参数缩小范围，再在 Java 里
         * 做大小写不敏感的比较。
         *
         * 参数仍然是参数化的 —— source 来自模型文件，但也不该成为注入面。
         */
        StringBuilder sql = new StringBuilder(
                "SELECT table_catalog, table_schema, table_name "
                        + "FROM information_schema.tables");
        List<String> params = new ArrayList<>();
        if (schema != null) {
            // 缩小范围：schema 名在 MySQL 里就是库名，在 PG/H2 里是 schema
            sql.append(" WHERE LOWER(table_schema) = LOWER(?)");
            params.add(schema);
        } else if (catalog != null) {
            // MySQL / Doris：库名放在 table_schema
            sql.append(" WHERE LOWER(table_schema) = LOWER(?)");
            params.add(catalog);
        }

        try (var ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setString(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // Java 侧比对：大小写不敏感，且要求精确匹配表名
                    // （之前用 LIKE 会因为 table_name='orders' 匹配到 'orders_v2'）
                    if (table.equalsIgnoreCase(rs.getString("table_name"))) {
                        return true;
                    }
                }
                return false;
            }
        }
    }

    /**
     * 用环境变量里的业务库配置开一个**临时连接**做校验。
     *
     * <p>与查询服务的连接池分开：校验是低频的一次性动作，
     * 借用一个池连接会让发布流程依赖查询服务的生命周期。
     * 用完立刻关。
     *
     * @return 连接；没配 {@code CAIRN_JDBC_URL} 时返回 null
     */
    public static Connection openFromEnv() throws SQLException {
        String url = System.getenv("CAIRN_JDBC_URL");
        if (url == null || url.isBlank()) {
            return null;
        }
        // 加超时：校验不该因为库半死而把发布流程挂住
        String withTimeout = url + (url.contains("?") ? "&" : "?")
                + "connectTimeout=" + (RuleDefaults.CONNECT_TIMEOUT_MS)
                + "&socketTimeout=" + RuleDefaults.READ_TIMEOUT_MS;
        return DriverManager.getConnection(withTimeout,
                System.getenv().getOrDefault("CAIRN_JDBC_USER", ""),
                System.getenv().getOrDefault("CAIRN_JDBC_PASSWORD", ""));
    }

    /** 超时常量。集中在这里，避免散落的魔法数字。 */
    private static final class RuleDefaults {
        static final int CONNECT_TIMEOUT_MS = 5000;
        static final int READ_TIMEOUT_MS = 10000;
    }
}
