package com.cairn.runtime;

import com.cairn.spec.auth.Policies;
import com.cairn.spec.ossie.OssieLoader;

import java.nio.file.Path;

/**
 * 启动入口。
 *
 * <pre>
 *   cairn serve model.yaml [--port 8080] [--open]
 * </pre>
 *
 * <p>{@code --open} 用全放行策略，**只用于本地开发**。
 * 不加它时用默认的全拒策略 —— 见 ADR-0007：漏配策略时全拒，
 * 至少是可见的报错，不会安静地越权。
 */
public final class Main {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(Main.class);

    /** 方言推断的日志只打一次 —— 这个方法会被多处调用。 */
    private static final java.util.concurrent.atomic.AtomicBoolean LOGGED_DIALECT_ONCE =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !"serve".equals(args[0])) {
            usage();
            System.exit(64);
        }
        // `serve file.yaml` —— 文件模式（旧）
        // `serve --store`      —— 配置库模式（ADR-0010），带管理台
        if ("--store".equals(args[1])) {
            runStoreMode(args);
            return;
        }
        var model = OssieLoader.load(Path.of(args[1]));

        int port = 8080;
        boolean open = false;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> {
                    if (i + 1 >= args.length) {
                        log.error("--port 缺参数");
                        System.exit(64);
                    }
                    port = Integer.parseInt(args[++i]);
                }
                case "--open" -> open = true;
                default -> {
                    log.error("未知参数：{}", args[i]);
                    System.exit(64);
                }
            }
        }

        log.info("模型 {}（{} 张表 / {} 个指标）",
                model.name(), model.datasets().size(), model.metrics().size());

        serveWith(port, com.cairn.runtime.config.ModelProvider.of(model), open,
                loadOntologyFromEnv());
    }

    /**
     * 起查询服务。
     *
     * <p>文件模式与配置库模式共用这一段 —— 区别只在模型从哪来。
     *
     * @param modelProvider 模型来源
     * @param open          是否用全放行策略
     */
    private static CairnServer serveWith(int port,
                                         com.cairn.runtime.config.ModelProvider modelProvider,
                                         boolean open,
                                         com.cairn.ontology.Ontology ontology)
            throws Exception {
        // 数据源从环境变量读。**不要从命令行读密码** ——
        // 命令行会进 shell 历史与进程列表。
        //   CAIRN_JDBC_URL / CAIRN_JDBC_USER / CAIRN_JDBC_PASSWORD / CAIRN_JDBC_DIALECT
        com.cairn.exec.DataSources sources = dataSourcesFromEnv();
        var runner = sources.isEmpty() ? null
                : new com.cairn.exec.QueryRunner(sources);
        if (runner == null) {
            log.warn("未配置数据源（CAIRN_JDBC_URL），/query 将返回 503，只能用 /compile。");
        }

        var audit = auditFromEnv();
        if (audit == null) {
            log.warn("未配置审计库（CAIRN_AUDIT_JDBC_URL），审计只写日志，无法查询。");
        }

        var policy = open ? Policies.open() : Policies.denyAll();
        if (open) {
            log.warn("--open 使用全放行策略，仅适用于本地开发。");
        } else {
            log.warn("使用默认的全拒策略：所有查询都会返回 FORBIDDEN。"
                    + "本地试用请加 --open；生产环境应实现自己的 AccessPolicy。");
        }

        // 池要能被服务关掉。静态类型是 DataSources，运行时才知道是不是池。
        java.lang.AutoCloseable pool =
                sources instanceof com.cairn.exec.HikariPooledDataSources p ? p : null;
        var auditPool = audit instanceof ClosableAudit ca ? ca : null;
        java.lang.AutoCloseable allPools = combine(pool, auditPool);

        return CairnServer.start(port, modelProvider, policy, runner,
                audit == null ? com.cairn.runtime.audit.AuditSink.stderr() : audit,
                allPools, ontology, datasourceDialect());
        // 不退出主线程 —— HttpServer 的线程池需要进程存活
    }

    /**
     * 配置库模式：模型来自 {@code cairn_model_version}，带管理台。
     *
     * <p>模型在发布前不能被查询 —— 这是 ADR-0010 的核心约束，
     * 也是这个模式下第一次启动会「什么都不能查」的原因。
     */
    private static void runStoreMode(String[] args) throws Exception {
        int port = 8080;
        int consolePort = 8081;
        boolean open = false;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--console-port" -> consolePort = Integer.parseInt(args[++i]);
                case "--open" -> open = true;
                default -> {
                    log.error("未知参数：{}", args[i]);
                    System.exit(64);
                }
            }
        }

        String storeUrl = System.getenv("CAIRN_STORE_JDBC_URL");
        if (storeUrl == null || storeUrl.isBlank()) {
            log.error("--store 模式需要 CAIRN_STORE_JDBC_URL（配置库）");
            System.exit(64);
        }
        var storeConn = java.sql.DriverManager.getConnection(storeUrl,
                System.getenv().getOrDefault("CAIRN_STORE_JDBC_USER", ""),
                System.getenv().getOrDefault("CAIRN_STORE_JDBC_PASSWORD", ""));

        var store = new com.cairn.runtime.config.ModelStore(storeConn);
        store.ensureSchema();
        var provider = new com.cairn.runtime.config.StoreBackedProvider(store);

        log.info("配置库模式。模型来自 cairn_model_version。");
        log.info("提醒：没有已发布版本的模型不能被查询（ADR-0010）。");

        // 影响面分析要读审计库。这里单独开一条连接 ——
        // 与审计写入的池分开：影响面是低频的批量读，
        // 混进写入池会占用写路径的连接。
        java.sql.Connection auditReadConn = null;
        String auditUrl = System.getenv("CAIRN_AUDIT_JDBC_URL");
        if (auditUrl != null && !auditUrl.isBlank()) {
            try {
                auditReadConn = java.sql.DriverManager.getConnection(auditUrl,
                        System.getenv().getOrDefault("CAIRN_AUDIT_JDBC_USER", ""),
                        System.getenv().getOrDefault("CAIRN_AUDIT_JDBC_PASSWORD", ""));
                log.info("影响面分析可读审计库");
            } catch (java.sql.SQLException e) {
                // 读不了不影响服务本身 —— 只是影响面显示「不可用」
                log.warn("影响面无法读审计库：{}。发布页会显示「无法分析」。", e.getMessage());
            }
        }

        var admin = com.cairn.runtime.config.ModelAdminServer.start(
                consolePort, store, auditReadConn, datasourceDialect().name());

        // 生效本体优先从库里取（ADR-0014）；库里没有已发布版本时才用文件。
        var ontology = loadOntology(store);
        admin.setActiveOntology(ontology);
        Runtime.getRuntime().addShutdownHook(new Thread(admin::stop));

        // 查询服务复用文件模式的那套（数据源、审计、池）
        var queryServer = serveWith(port, provider, open, ontology);
        // 本体在配置台里发布后要让查询侧立刻拿到新的，否则要重启才生效
        admin.onOntologyChanged(queryServer::swapOntology);
    }

    /**
     * 取生效本体：**先库后文件**。
     *
     * <p>库里有已发布版本时用库里的（配置台能改）；没有才回落到文件
     * （兼容旧部署）。两者都没有就是空本体 —— 闭包展开不启用。
     *
     * <p>顺序不能反：文件优先的话，配置台里改了本体但不生效，
     * 而用户以为生效了。
     */
    private static com.cairn.ontology.Ontology loadOntology(
            com.cairn.runtime.config.ModelStore store) {
        try {
            var os = new com.cairn.runtime.config.OntologyStore(store.connection());
            var all = os.list();
            for (var summary : all) {
                var pub = os.published(summary.id());
                if (pub.isPresent()) {
                    var o = com.cairn.runtime.config.OntologyStore.toOntology(pub.get().doc());
                    log.info("本体从配置库加载：{} v{}（{} 个概念）",
                            summary.name(), pub.get().versionNo(), o.concepts().size());
                    return o;
                }
            }
            log.info("配置库里没有已发布的本体，回落到文件");
        } catch (Exception e) {
            log.warn("读取配置库本体失败：{}，回落到文件", e.getMessage());
        }
        return loadOntologyFromEnv();
    }

    /**
     * 从 {@code CAIRN_ONTOLOGY_FILE} 加载本体。
     *
     * <p>不配就是没有本体 —— 那时概念闭包展开退化成恒等变换，
     * 行为与 M4 之前完全一致。**不因为「没配本体」而改变查询结果。**
     */
    private static com.cairn.ontology.Ontology loadOntologyFromEnv() {
        String path = System.getenv("CAIRN_ONTOLOGY_FILE");
        if (path == null || path.isBlank()) {
            log.info("未配置本体（CAIRN_ONTOLOGY_FILE），概念闭包展开不启用");
            return com.cairn.ontology.Ontology.empty();
        }
        try {
            var o = com.cairn.ontology.Ontology.load(java.nio.file.Path.of(path));
            log.info("本体已加载：{}（{} 个概念，其中 {} 个有子类型）",
                    o.name(), o.concepts().size(), o.conceptsWithChildren());
            return o;
        } catch (Exception e) {
            // 本体加载失败**不阻止启动** —— 但要说清楚「展开没生效」。
            // 静默降级成空本体会让用户以为筛选含子类型了，而实际没有。
            log.error("本体加载失败：{}。概念闭包展开**不启用**。", e.getMessage());
            return com.cairn.ontology.Ontology.empty();
        }
    }

    /**
     * 从环境变量建审计。
     *
     * <p>审计库与业务库分开：<b>不要写进业务库</b>。
     * 理由（ADR-0009 的另一面）：审计表如果和业务表在同一个库，
     * 一个 SQL 注入或误操作就能同时改业务数据与审计痕迹。
     *
     * <pre>
     *   CAIRN_AUDIT_JDBC_URL / CAIRN_AUDIT_JDBC_USER / CAIRN_AUDIT_JDBC_PASSWORD
     *   CAIRN_AUDIT_SENSITIVE_FIELDS=phone,id_card,email
     * </pre>
     */
    private static com.cairn.runtime.audit.AuditSink auditFromEnv() {
        String url = System.getenv("CAIRN_AUDIT_JDBC_URL");
        if (url == null || url.isBlank()) {
            return null;
        }
        String user = System.getenv().getOrDefault("CAIRN_AUDIT_JDBC_USER", "");
        String pass = System.getenv().getOrDefault("CAIRN_AUDIT_JDBC_PASSWORD", "");
        String sensitive = System.getenv().getOrDefault("CAIRN_AUDIT_SENSITIVE_FIELDS", "");
        java.util.Set<String> fields = java.util.Arrays.stream(sensitive.split(","))
                .map(String::trim).filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));

        try {
            // **审计库也池化**。审计是同步写的（ADR-0009），
            // 持有一条连接会让并发写串行化，而且连接断了就永久失效 ——
            // 表现是「从某一刻起审计全丢」，且没人发现。
            //
            // 审计写入是短事务、低频（每请求一次），池不用大。
            // 但也不能是 1 —— 那样与单连接无异。
            var poolSettings = new com.cairn.exec.DataSourceConfig.PoolSettings(
                    4, 1,
                    envLong("CAIRN_AUDIT_CONNECTION_TIMEOUT_MS", 5_000),
                    600_000, 1_800_000);
            var ds = com.cairn.exec.HikariPooledDataSources.pooled(
                    "cairn-audit", url, user, pass, poolSettings);

            var sink = new com.cairn.runtime.audit.JdbcAuditSink(ds, fields);
            sink.ensureTable();
            log.info("审计库已连接（池 4），脱敏字段：{}", fields);
            return new ClosableAudit(sink, ds);
        } catch (RuntimeException | java.sql.SQLException e) {
            // 审计库连不上时**不能静默降级成 stderr 就完事** ——
            // 运维以为有审计，其实没有。明确报错，让人修。
            log.error("审计库连接失败：{}", e.getMessage());
            log.warn("本次以日志审计运行 —— 不可查询，请尽快修复。");
            return com.cairn.runtime.audit.AuditSink.stderr();
        }
    }

    /** 审计 sink 与它背后的池，服务停止时一起关。 */
    private record ClosableAudit(com.cairn.runtime.audit.AuditSink sink,
                                 java.lang.AutoCloseable pool)
            implements com.cairn.runtime.audit.AuditSink, java.lang.AutoCloseable {
        @Override
        public void record(com.cairn.runtime.audit.AuditRecord r) {
            sink.record(r);
        }

        @Override
        public void close() throws Exception {
            pool.close();
        }
    }

    /** 把两个可关闭资源合成一个。任一为 null 时返回另一个。 */
    private static java.lang.AutoCloseable combine(java.lang.AutoCloseable a,
                                                   java.lang.AutoCloseable b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return () -> {
            try {
                a.close();
            } finally {
                b.close();
            }
        };
    }

    private static long envLong(String key, long fallback) {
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

    /**
     * 从环境变量建数据源。
     *
     * <p>一个数据源覆盖模型里所有 dataset —— 用它的 source 前缀作为名字。
     * 多数据源支持留到需要时再加；现在硬塞进来会让配置格式复杂化，
     * 而绝大多数部署是单库。
     */
    /**
     * 建数据源。
     *
     * <p>配置库模式下模型是动态的，所以数据源名不能从某个具体模型的
     * dataset 推断 —— 用一个固定的通用名。
     * 查询时需要按模型里 dataset 的 source 前缀去匹配，
     * 而那个匹配在 {@code QueryRunner.datasourceFor} 里做。
     */
    private static com.cairn.exec.DataSources dataSourcesFromEnv() {
        String url = System.getenv("CAIRN_JDBC_URL");
        if (url == null || url.isBlank()) {
            return new com.cairn.exec.DataSources(java.util.List.of());
        }
        // 见下方 return：有 URL 时返回 HikariPooledDataSources（它是 AutoCloseable）
        var dialect = datasourceDialect();
        String user = System.getenv().getOrDefault("CAIRN_JDBC_USER", "");
        String pass = System.getenv().getOrDefault("CAIRN_JDBC_PASSWORD", "");

        // 配置库模式下模型是动态的 —— 启动时不知道会有哪些 dataset，
        // 所以用一个通配名。QueryRunner 找不到具体名字时会回落到它。
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        names.add("*");
        // 池参数从环境变量读 —— 合适的值取决于「几个应用实例 +
        // 数据库能承受多少连接」，那不是引擎能猜的。
        var poolSettings = new com.cairn.exec.DataSourceConfig.PoolSettings(
                (int) envLong("CAIRN_POOL_SIZE", 10),
                (int) envLong("CAIRN_POOL_MIN_IDLE", 2),
                envLong("CAIRN_POOL_CONNECTION_TIMEOUT_MS", 10_000),
                envLong("CAIRN_POOL_IDLE_TIMEOUT_MS", 600_000),
                envLong("CAIRN_POOL_MAX_LIFETIME_MS", 1_800_000));

        var configs = names.stream()
                .map(n -> new com.cairn.exec.DataSourceConfig(
                        n, dialect, url, user, pass, poolSettings))
                .toList();
        log.info("数据源：{}（{}，池 {}）", names, dialect.name(), poolSettings.maxPoolSize());
        return new com.cairn.exec.HikariPooledDataSources(configs);
    }

    /**
     * 数据源方言。
     *
     * <p><b>默认不再是 postgresql。</b> 之前无论配的是 MySQL 还是 Doris，只要没写
     * {@code CAIRN_JDBC_DIALECT} 就一律当 PostgreSQL —— 生成的双引号标识符在
     * MySQL 里是语法错误，而启动日志还打印「postgresql」，看不出问题出在哪。
     * 现在按 JDBC URL 推断。
     *
     * <p>推断不出来时**报错退出**，不落到某个默认值 —— 猜错方言的后果是
     * 查询全部失败，或者更糟：标识符被宽松模式当字面量，数字还在但不对。
     */
    static com.cairn.spec.emit.SqlDialect datasourceDialect() {
        String configured = System.getenv("CAIRN_JDBC_DIALECT");
        String url = System.getenv("CAIRN_JDBC_URL");
        var r = resolveDialect(configured, url);
        if (r.error() != null) {
            log.error(r.error());
            System.exit(64);
        }
        if (r.inferred() && LOGGED_DIALECT_ONCE.compareAndSet(false, true)) {
            // 只打一次。这个方法在配置台、查询服务、监听三处各调一次，
            // 三行一样的日志会让人以为「配了三个数据源」。
            log.info("方言未配置，按 JDBC URL 推断为：{}", r.dialect().name());
        }
        return r.dialect();
    }

    /**
     * 方言解析结果。{@code inferred} 只用于决定要不要打日志。
     */
    record DialectResolution(
            com.cairn.spec.emit.SqlDialect dialect, boolean inferred, String error) {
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
    static DialectResolution resolveDialect(String configured, String url) {
        if (configured != null && !configured.isBlank()) {
            try {
                return new DialectResolution(
                        com.cairn.spec.emit.SqlDialect.of(configured), false, null);
            } catch (IllegalArgumentException e) {
                return new DialectResolution(null, false, e.getMessage());
            }
        }
        if (url == null || url.isBlank()) {
            // 没有数据源：方言用不到，给个值让调用方不必判空
            return new DialectResolution(
                    com.cairn.spec.emit.SqlDialect.POSTGRESQL, false, null);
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
        return new DialectResolution(
                com.cairn.spec.emit.SqlDialect.of(inferred), true, null);
    }

    private static void usage() {
        System.out.println("""
                cairn —— 只输出可证明正确的数字的语义层

                用法:
                  cairn serve <model.yaml> [--port 8080] [--open]

                  --open   全放行策略（仅本地开发）。不加则默认全拒。

                环境变量:
                  CAIRN_JDBC_URL / USER / PASSWORD / DIALECT
                            业务库。配了才能用 /query
                  CAIRN_AUDIT_JDBC_URL / USER / PASSWORD
                            审计库（**不要与业务库同一个**）
                  CAIRN_AUDIT_SENSITIVE_FIELDS
                            逗号分隔。这些字段的筛选值在审计里脱敏

                  CAIRN_POOL_SIZE=10                业务库连接池大小
                  CAIRN_POOL_MIN_IDLE=2
                  CAIRN_POOL_CONNECTION_TIMEOUT_MS=10000
                  CAIRN_POOL_IDLE_TIMEOUT_MS=600000
                  CAIRN_POOL_MAX_LIFETIME_MS=1800000
                  CAIRN_AUDIT_CONNECTION_TIMEOUT_MS=5000
                """);
    }
}
