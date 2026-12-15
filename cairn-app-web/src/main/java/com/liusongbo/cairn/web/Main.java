package com.liusongbo.cairn.web;

import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.ossie.OssieLoader;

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

        serveWith(port, com.liusongbo.cairn.web.config.ModelProvider.of(model), open,
                RuntimeConfig.ontologyFromFile());
    }

    /**
     * 注册表里的数据源。为空时返回 null，调用方回落到环境变量。
     *
     * <p>为什么「一个都没有」就回落而不是报错：注册表是新增能力，
     * 老部署没有那张表、也没有记录。要求他们先迁移才能启动，
     * 会让一次升级变成一次停机。
     */
    private static com.liusongbo.cairn.exec.DataSources dataSourcesFromStore(
            com.liusongbo.cairn.web.config.ModelStore store) {
        try {
            var configs = new com.liusongbo.cairn.web.config.DataSourceStore(store.connection())
                    .toConfigs();
            if (configs.isEmpty()) {
                return null;
            }
            log.info("数据源来自注册表：{}",
                    configs.stream().map(com.liusongbo.cairn.exec.DataSourceConfig::name).toList());
            return new com.liusongbo.cairn.exec.HikariPooledDataSources(configs);
        } catch (Exception e) {
            log.warn("读数据源注册表失败，回落到环境变量：{}", e.getMessage());
            return null;
        }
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
                                         com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                                         boolean open,
                                         com.liusongbo.cairn.ontology.Ontology ontology)
            throws Exception {
        return serveWith(port, modelProvider, open, ontology, null);
    }

    /**
     * @param storeSources 注册表里的数据源。null 时用环境变量里的通配数据源
     */
    private static CairnServer serveWith(int port,
                                         com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                                         boolean open,
                                         com.liusongbo.cairn.ontology.Ontology ontology,
                                         com.liusongbo.cairn.exec.DataSources storeSources)
            throws Exception {
        // 数据源从环境变量读。**不要从命令行读密码** ——
        // 命令行会进 shell 历史与进程列表。
        //   CAIRN_JDBC_URL / CAIRN_JDBC_USER / CAIRN_JDBC_PASSWORD / CAIRN_JDBC_DIALECT
        com.liusongbo.cairn.exec.DataSources sources =
                storeSources != null ? storeSources : dataSourcesFromEnv();
        var runner = sources.isEmpty() ? null
                : new com.liusongbo.cairn.exec.QueryRunner(sources);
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
                sources instanceof com.liusongbo.cairn.exec.HikariPooledDataSources p ? p : null;
        var auditPool = audit instanceof ClosableAudit ca ? ca : null;
        java.lang.AutoCloseable allPools = combine(pool, auditPool);

        // 默认方言：注册表里所有数据源方言一致时用它。
        //
        // 不能回落到环境变量推断 —— 注册表模式下 CAIRN_JDBC_URL 可能
        // 根本没设，那会落到 PostgreSQL，于是 MySQL 数据源拿到的 SQL
        // 全是双引号，执行时报语法错，而错误看起来像 SQL 生成器坏了。
        var dialect = storeSources != null
                ? dialectOfSources(storeSources, datasourceDialect())
                : datasourceDialect();
        return CairnServer.start(port, modelProvider, policy, runner,
                audit == null ? com.liusongbo.cairn.web.audit.AuditSink.stderr() : audit,
                allPools, ontology, dialect);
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

        var store = new com.liusongbo.cairn.web.config.ModelStore(storeConn);
        store.ensureSchema();
        var provider = new com.liusongbo.cairn.web.config.StoreBackedProvider(store);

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

        var admin = com.liusongbo.cairn.web.config.AdminServer.start(
                consolePort, store, auditReadConn, datasourceDialect().name());
        // 界面要说实话：--open 下策略存了也不生效
        admin.setPolicyEnforced(!open);

        // 生效本体优先从库里取（ADR-0014）；库里没有已发布版本时才用文件。
        // 带 enabled 标记：它决定「模型声明概念时要不要校验」。
        // 不能只看概念集是否为空 —— 空本体与从未配置在类型上无法区分。
        var active = RuntimeConfig.activeOntology(store);
        var ontology = active.ontology();
        admin.setActiveOntology(ontology, active.enabled());
        Runtime.getRuntime().addShutdownHook(new Thread(admin::stop));

        // 查询服务复用文件模式的那套（数据源、审计、池）
        // 数据源：注册表优先，环境变量兜底。
        //
        // 注册表里一个都没有时，回落到旧的单通配数据源 ——
        // 那是最早的部署方式，不能因为加了注册表就让老部署起不来。
        var storeSources = dataSourcesFromStore(store);
        var queryServer = serveWith(port, provider, open, ontology, storeSources);
        // 发布前校验要能连到**业务库**。配置库模式下业务库来自数据源注册表，
        // 与 CAIRN_JDBC_URL 无关 —— 不接这一段的话，发布校验永远走「跳过」：
        // 界面显示「已发布」，而表是否存在、闭包表是否完整一项都没验过。
        if (storeSources != null && !storeSources.isEmpty()) {
            admin.setBusinessConnections(
                    name -> {
                        try {
                            return storeSources.connect(name);
                        } catch (java.sql.SQLException e) {
                            throw new IllegalStateException(e.getMessage(), e);
                        }
                    },
                    name -> {
                        var c = storeSources.config(name);
                        return c == null ? datasourceDialect().name() : c.dialect().name();
                    });
        }
        // 试查要转发到查询服务 —— 走真实链路，结果也进审计
        admin.setQueryBase("http://127.0.0.1:" + port);
        // 本体在配置台里发布后要让查询侧立刻拿到新的，否则要重启才生效
        admin.onOntologyChanged(queryServer::swapOntology);

        // 权限策略同样来自库（ADR-0007 默认拒绝）。
        //
        // 顺序很重要：serveWith 先给了全拒，这里再换成库里那份。
        // 反过来做的话，从建服务到读库之间有一个窗口是全放行 ——
        // 那段时间进来的查询会看到全部数据。
        if (open) {
            log.warn("--open 忽略库里的权限策略。保存策略后会立即生效。");
        } else {
            var stored = admin.loadPolicy();
            queryServer.swapPolicy(stored);
            String desc = stored instanceof com.liusongbo.cairn.spec.auth.RuleBasedPolicy r
                    ? (r.rules().isEmpty() ? "未配置（全拒）" : r.rules().size() + " 条规则")
                    : stored.getClass().getSimpleName();
            log.info("权限策略：{}", desc);
        }
        // 配置台保存后热更新。**必须接** —— 不接的话运维改了策略，
        // 查询侧还是旧的，而界面上显示「已保存」。
        admin.onPolicyChanged(queryServer::swapPolicy);
    }

    /** 委托给 {@link RuntimeConfig} —— 与 MCP 入口共用同一套「先库后文件」顺序。 */
    private static com.liusongbo.cairn.ontology.Ontology loadOntology(
            com.liusongbo.cairn.web.config.ModelStore store) {
        return RuntimeConfig.ontology(store);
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
    private static com.liusongbo.cairn.web.audit.AuditSink auditFromEnv() {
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
            var poolSettings = new com.liusongbo.cairn.exec.DataSourceConfig.PoolSettings(
                    4, 1,
                    envLong("CAIRN_AUDIT_CONNECTION_TIMEOUT_MS", 5_000),
                    600_000, 1_800_000);
            var ds = com.liusongbo.cairn.exec.HikariPooledDataSources.pooled(
                    "cairn-audit", url, user, pass, poolSettings);

            var sink = new com.liusongbo.cairn.web.audit.JdbcAuditSink(ds, fields);
            sink.ensureTable();
            log.info("审计库已连接（池 4），脱敏字段：{}", fields);
            return new ClosableAudit(sink, ds);
        } catch (RuntimeException | java.sql.SQLException e) {
            // 审计库连不上时**不能静默降级成 stderr 就完事** ——
            // 运维以为有审计，其实没有。明确报错，让人修。
            log.error("审计库连接失败：{}", e.getMessage());
            log.warn("本次以日志审计运行 —— 不可查询，请尽快修复。");
            return com.liusongbo.cairn.web.audit.AuditSink.stderr();
        }
    }

    /** 审计 sink 与它背后的池，服务停止时一起关。 */
    private record ClosableAudit(com.liusongbo.cairn.web.audit.AuditSink sink,
                                 java.lang.AutoCloseable pool)
            implements com.liusongbo.cairn.web.audit.AuditSink, java.lang.AutoCloseable {
        @Override
        public void record(com.liusongbo.cairn.web.audit.AuditRecord r) {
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

    /** 委托给 {@link RuntimeConfig}。 */
    /**
     * 注册表数据源的公共方言。
     *
     * <p>全部一致时用它；不一致时保留 {@code fallback}（环境变量推断的结果），
     * 因为那种情况下「默认方言」本身没有正确答案 —— 调用方必须显式传
     * {@code dialect}，而保留 fallback 至少让只查单一数据源的请求仍能跑。
     */
    private static com.liusongbo.cairn.spec.emit.SqlDialect dialectOfSources(
            com.liusongbo.cairn.exec.DataSources sources,
            com.liusongbo.cairn.spec.emit.SqlDialect fallback) {
        java.util.Set<com.liusongbo.cairn.spec.emit.SqlDialect> dialects = new java.util.LinkedHashSet<>();
        for (String name : sources.names()) {
            var c = sources.config(name);
            if (c != null) {
                dialects.add(c.dialect());
            }
        }
        if (dialects.size() == 1) {
            return dialects.iterator().next();
        }
        if (dialects.size() > 1) {
            log.warn("注册表里的数据源方言不一致：{}。请求必须显式指定 dialect。",
                    dialects);
        }
        return fallback;
    }

    private static com.liusongbo.cairn.exec.DataSources dataSourcesFromEnv() {
        return RuntimeConfig.dataSources();
    }

    static com.liusongbo.cairn.spec.emit.SqlDialect datasourceDialect() {
        return RuntimeConfig.dialect();
    }

    /** 保留签名给测试用，实现委托给 {@link RuntimeConfig#resolveDialect}。 */
    static RuntimeConfig.DialectResolution resolveDialect(String configured, String url) {
        return RuntimeConfig.resolveDialect(configured, url);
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
