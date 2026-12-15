package com.liusongbo.cairn.web;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.HikariPooledDataSources;
import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.config.ModelProvider;
import com.liusongbo.cairn.web.config.ModelStore;
import com.liusongbo.cairn.web.config.OntologyStore;
import com.liusongbo.cairn.web.config.StoreBackedProvider;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 从环境变量读取运行配置 —— HTTP 服务与 MCP server 共用这一份。
 *
 * <h2>为什么抽出来</h2>
 *
 * <p>MCP 加进来之后，两个入口（{@code cairn serve} 与 {@code cairn mcp}）
 * 需要同一套环境变量。如果各自解析一遍，迟早会分歧：
 * 例如方言推断一边加了 {@code jdbc:doris:}、另一边忘了，
 * 那么同一个模型在 HTTP 下查得对、在 MCP 下 SQL 语法错。
 *
 * <p>提取的是**读取与推断**，不是连接管理 —— 数据源对象仍由调用方
 * 持有并在停止时关闭。
 *
 * <h2>失败处理</h2>
 *
 * <p>方言推断失败、配置库连不上这类问题**直接抛异常**，由入口决定退出码。
 * 不在这里 {@code System.exit} —— 那会让这个类不可测。
 */
public final class RuntimeConfig {

    private static final Logger log = LoggerFactory.getLogger(RuntimeConfig.class);

    /** 方言推断的日志只打一次 —— 这个方法会被多处调用。 */
    private static final java.util.concurrent.atomic.AtomicBoolean LOGGED_DIALECT_ONCE =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private RuntimeConfig() {
    }

    // ────────────────────────────────────────────────────────
    // 数据源
    // ────────────────────────────────────────────────────────

    /**
     * 业务数据源。没配 {@code CAIRN_JDBC_URL} 时返回空的 {@link DataSources}。
     *
     * <p>用通配名 {@code "*"} —— 配置库模式下模型是动态的，启动时不知道
     * 会有哪些 dataset。查询时按模型里 dataset 的 source 前缀匹配，
     * 匹配不到才回落到通配。
     */
    public static DataSources dataSources() {
        String url = System.getenv("CAIRN_JDBC_URL");
        if (url == null || url.isBlank()) {
            return new DataSources(java.util.List.of());
        }
        SqlDialect dialect = dialect();
        String user = System.getenv().getOrDefault("CAIRN_JDBC_USER", "");
        String pass = System.getenv().getOrDefault("CAIRN_JDBC_PASSWORD", "");

        var poolSettings = new DataSourceConfig.PoolSettings(
                (int) envLong("CAIRN_POOL_SIZE", 10),
                (int) envLong("CAIRN_POOL_MIN_IDLE", 2),
                envLong("CAIRN_POOL_CONNECTION_TIMEOUT_MS", 10_000),
                envLong("CAIRN_POOL_IDLE_TIMEOUT_MS", 600_000),
                envLong("CAIRN_POOL_MAX_LIFETIME_MS", 1_800_000));

        Set<String> names = new LinkedHashSet<>();
        names.add("*");
        log.info("数据源：{}（{}，池 {}）", names, dialect.name(), poolSettings.maxPoolSize());
        var configs = names.stream()
                .map(n -> new DataSourceConfig(n, dialect, url, user, pass, poolSettings))
                .toList();
        return new HikariPooledDataSources(configs);
    }

    /**
     * 数据源方言。
     *
     * <p><b>默认不再是 postgresql。</b> 之前无论配的是 MySQL 还是 Doris，
     * 只要没写 {@code CAIRN_JDBC_DIALECT} 就一律当 PostgreSQL ——
     * 生成的双引号标识符在 MySQL 里是语法错误，而启动日志还打印
     * 「postgresql」，看不出问题出在哪。现在按 JDBC URL 推断，
     * 推断不出来直接报错，不落到某个默认值。
     *
     * @throws IllegalStateException 推断失败
     */
    public static SqlDialect dialect() {
        var r = resolveDialect(System.getenv("CAIRN_JDBC_DIALECT"),
                System.getenv("CAIRN_JDBC_URL"));
        if (r.error() != null) {
            throw new IllegalStateException(r.error());
        }
        if (r.inferred() && LOGGED_DIALECT_ONCE.compareAndSet(false, true)) {
            log.info("方言未配置，按 JDBC URL 推断为：{}", r.dialect().name());
        }
        return r.dialect();
    }

    /** 方言解析结果。{@code inferred} 只用于决定要不要打日志。 */
    public record DialectResolution(SqlDialect dialect, boolean inferred, String error) {
    }

    /**
     * 方言解析的纯函数版本 —— 好测。
     *
     * <p>规则：显式配置优先；没配置按 JDBC URL 前缀推断；推断不出来就报错。
     *
     * <p>**最后一步不能落到默认值。** 之前无条件默认 postgresql，
     * 连 MySQL 数据源都当 PG 处理 —— 生成的 {@code "col"} 在 MySQL 里
     * 只是字符串字面量，查询全部失败，而日志显示「postgresql」，
     * 排查的人根本想不到问题在方言上。
     */
    public static DialectResolution resolveDialect(String configured, String url) {
        if (configured != null && !configured.isBlank()) {
            try {
                return new DialectResolution(SqlDialect.of(configured), false, null);
            } catch (IllegalArgumentException e) {
                return new DialectResolution(null, false, e.getMessage());
            }
        }
        if (url == null || url.isBlank()) {
            // 没有数据源：方言用不到，给个值让调用方不必判空
            return new DialectResolution(SqlDialect.POSTGRESQL, false, null);
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        String inferred = lower.startsWith("jdbc:mysql:") ? "mysql"
                : lower.startsWith("jdbc:postgresql:") ? "postgresql"
                : lower.startsWith("jdbc:doris:") ? "doris"
                : null;
        if (inferred == null) {
            return new DialectResolution(null, false,
                    "无法从 CAIRN_JDBC_URL 推断方言。"
                            + "请显式设置 CAIRN_JDBC_DIALECT（mysql / postgresql / doris）");
        }
        return new DialectResolution(SqlDialect.of(inferred), true, null);
    }

    // ────────────────────────────────────────────────────────
    // 本体
    // ────────────────────────────────────────────────────────

    /**
     * 生效的本体，以及**本体能力是否启用**。
     *
     * <p>启用意味着：模型里声明的概念会被校验。来源有两处 ——
     * 配置库里存在已发布版本，或配了 {@code CAIRN_ONTOLOGY_FILE}。
     * 两者都没有就是「没用本体」，此时模型声明概念也不报错。
     *
     * <p>为什么要单独带这个布尔：{@code Ontology.empty()} 无法区分
     * 「从未配置」与「配置了一个空的本体」，而两者应当区别对待。
     */
    public record ActiveOntology(Ontology ontology, boolean enabled) {
    }

    /**
     * 取生效本体：**先库后文件**。
     *
     * <p>库里有已发布版本时用库里的（配置台能改）；没有才回落到文件
     * （兼容旧部署）。两者都没有就是空本体 —— 闭包展开不启用。
     *
     * <p>顺序不能反：文件优先的话，配置台里改了本体但不生效，
     * 而用户以为生效了。
     *
     * @param store 配置库。为 null 时只看文件
     */
    public static ActiveOntology activeOntology(ModelStore store) {
        if (store != null) {
            try {
                var os = new OntologyStore(store.connection());
                // 选「最近发布」而不是「list() 第一个」。
                // 后者按名字排序，与运行时「发布即生效」的规则不一致 ——
                // 表现是重启前后生效的本体变了，而用户看不出为什么。
                // 详见 OntologyStore.latestPublished 的注释。
                var summary = os.latestPublished().orElse(null);
                if (summary != null) {
                    var pub = os.published(summary.id()).orElseThrow();
                    var o = OntologyStore.toOntology(pub.doc());
                    log.info("本体从配置库加载：{} v{}（{} 个概念）",
                            summary.name(), pub.versionNo(), o.concepts().size());
                    // 已发布版本存在 → 启用，即使它一个概念都没有
                    return new ActiveOntology(o, true);
                }
                log.info("配置库里没有已发布的本体，回落到文件");
            } catch (Exception e) {
                log.warn("读取配置库本体失败：{}，回落到文件", e.getMessage());
            }
        }
        return activeOntologyFromFile();
    }

    public static Ontology ontology(ModelStore store) {
        return activeOntology(store).ontology();
    }

    /**
     * 从 {@code CAIRN_ONTOLOGY_FILE} 加载本体，并报告是否启用。
     *
     * <p>配了文件就算启用 —— 即便文件里没有概念。
     */
    public static ActiveOntology activeOntologyFromFile() {
        String path = System.getenv("CAIRN_ONTOLOGY_FILE");
        if (path == null || path.isBlank()) {
            log.info("未配置本体（CAIRN_ONTOLOGY_FILE），概念闭包展开不启用");
            return new ActiveOntology(Ontology.empty(), false);
        }
        try {
            var o = Ontology.load(Path.of(path));
            log.info("本体已加载：{}（{} 个概念，其中 {} 个有子类型）",
                    o.name(), o.concepts().size(), o.conceptsWithChildren());
            return new ActiveOntology(o, true);
        } catch (Exception e) {
            // 本体加载失败**不阻止启动** —— 但要说清楚「展开没生效」。
            // 静默降级成空本体会让用户以为筛选含子类型了，而实际没有。
            log.error("本体加载失败：{}。概念闭包展开**不启用**。", e.getMessage());
            return new ActiveOntology(Ontology.empty(), false);
        }
    }

    /**
     * 从 {@code CAIRN_ONTOLOGY_FILE} 加载本体。
     *
     * <p>不配就是没有本体 —— 那时概念闭包展开退化成恒等变换，
     * 行为与 M4 之前完全一致。**不因为「没配本体」而改变查询结果。**
     */
    public static Ontology ontologyFromFile() {
        return activeOntologyFromFile().ontology();
    }

    // ────────────────────────────────────────────────────────
    // 配置库
    // ────────────────────────────────────────────────────────

    /**
     * 打开配置库（{@code CAIRN_STORE_JDBC_URL}）。没配返回 null。
     *
     * <p>返回的 {@link ModelStore} 持有连接，调用方负责关闭。
     */
    public static ModelStore store() throws java.sql.SQLException {
        String url = System.getenv("CAIRN_STORE_JDBC_URL");
        if (url == null || url.isBlank()) {
            return null;
        }
        var conn = java.sql.DriverManager.getConnection(url,
                System.getenv().getOrDefault("CAIRN_STORE_JDBC_USER", ""),
                System.getenv().getOrDefault("CAIRN_STORE_JDBC_PASSWORD", ""));
        var store = new ModelStore(conn);
        try {
            store.ensureSchema();
        } catch (java.io.IOException e) {
            throw new java.sql.SQLException("建配置表失败：" + e.getMessage(), e);
        }
        return store;
    }

    /** 模型来源：库里有已发布版本就用库，否则用文件。 */
    public static ModelProvider modelProvider(ModelStore store, Path modelFile)
            throws java.io.IOException {
        if (store != null) {
            return new StoreBackedProvider(store);
        }
        return ModelProvider.of(OssieLoader.load(modelFile));
    }

    // ────────────────────────────────────────────────────────
    // 审计
    // ────────────────────────────────────────────────────────

    /** 审计库配置的三元组。没配时为 null。 */
    public record AuditConfig(String url, String user, String password, Set<String> sensitive) {
    }

    public static AuditConfig auditConfig() {
        String url = System.getenv("CAIRN_AUDIT_JDBC_URL");
        if (url == null || url.isBlank()) {
            return null;
        }
        String sensitive = System.getenv().getOrDefault("CAIRN_AUDIT_SENSITIVE_FIELDS", "");
        Set<String> fields = java.util.Arrays.stream(sensitive.split(","))
                .map(String::trim).filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        return new AuditConfig(url,
                System.getenv().getOrDefault("CAIRN_AUDIT_JDBC_USER", ""),
                System.getenv().getOrDefault("CAIRN_AUDIT_JDBC_PASSWORD", ""),
                fields);
    }

    public static long envLong(String key, long fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            log.warn("环境变量 {} 不是数字，用默认值 {}", key, fallback);
            return fallback;
        }
    }
}
