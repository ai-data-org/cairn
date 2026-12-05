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

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !"serve".equals(args[0])) {
            usage();
            System.exit(64);
        }
        var model = OssieLoader.load(Path.of(args[1]));

        int port = 8080;
        boolean open = false;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("--port 缺参数");
                        System.exit(64);
                    }
                    port = Integer.parseInt(args[++i]);
                }
                case "--open" -> open = true;
                default -> {
                    System.err.println("未知参数:" + args[i]);
                    System.exit(64);
                }
            }
        }

        // 数据源从环境变量读。**不要从命令行读密码** ——
        // 命令行会进 shell 历史与进程列表。
        //
        //   CAIRN_JDBC_URL / CAIRN_JDBC_USER / CAIRN_JDBC_PASSWORD
        //   CAIRN_JDBC_DIALECT（默认 postgresql）
        com.cairn.exec.DataSources sources = dataSourcesFromEnv(model);
        var runner = sources.isEmpty() ? null
                : new com.cairn.exec.QueryRunner(sources);
        if (runner == null) {
            System.err.println("[cairn] 未配置数据源（CAIRN_JDBC_URL），"
                    + "/query 将返回 503，只能用 /compile。");
        }

        var audit = auditFromEnv();
        if (audit == null) {
            System.err.println("[cairn] 未配置审计库（CAIRN_AUDIT_JDBC_URL），"
                    + "审计只打到 stderr，无法查询。");
        }

        var policy = open ? Policies.open() : Policies.denyAll();
        if (open) {
            System.err.println("[cairn] 注意：--open 使用全放行策略，仅适用于本地开发。");
        } else {
            System.err.println("[cairn] 使用默认的全拒策略。要放行需要自己实现 AccessPolicy 并改这里。");
        }

        System.err.println("[cairn] 模型:" + model.name()
                + "（" + model.datasets().size() + " 张表 / "
                + model.metrics().size() + " 个指标）");

        // 池要能被服务关掉。静态类型是 DataSources，运行时才知道是不是池 ——
        // 显式判一次，而不是把类型放宽成 AutoCloseable 到处传。
        java.lang.AutoCloseable pool =
                sources instanceof com.cairn.exec.HikariPooledDataSources p ? p : null;

        CairnServer.start(port, model, policy, runner,
                audit == null ? com.cairn.runtime.audit.AuditSink.stderr() : audit,
                pool);
        // 不退出主线程 —— HttpServer 的线程池需要进程存活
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
            var conn = java.sql.DriverManager.getConnection(url, user, pass);
            var sink = new com.cairn.runtime.audit.JdbcAuditSink(conn, fields);
            sink.ensureTable();
            System.err.println("[cairn] 审计库已连接，脱敏字段:" + fields);
            return sink;
        } catch (java.sql.SQLException e) {
            // 审计库连不上时**不能静默降级成 stderr 就完事** ——
            // 运维以为有审计，其实没有。明确报错，让人修。
            System.err.println("[cairn] 审计库连接失败:" + e.getMessage());
            System.err.println("[cairn] 本次以 stderr 审计运行 —— 不可查询，请尽快修复。");
            return com.cairn.runtime.audit.AuditSink.stderr();
        }
    }

    /**
     * 从环境变量建数据源。
     *
     * <p>一个数据源覆盖模型里所有 dataset —— 用它的 source 前缀作为名字。
     * 多数据源支持留到需要时再加；现在硬塞进来会让配置格式复杂化，
     * 而绝大多数部署是单库。
     */
    private static com.cairn.exec.DataSources dataSourcesFromEnv(
            com.cairn.spec.model.SemanticModel model) {
        String url = System.getenv("CAIRN_JDBC_URL");
        if (url == null || url.isBlank()) {
            return new com.cairn.exec.DataSources(java.util.List.of());
        }
        // 见下方 return：有 URL 时返回 HikariPooledDataSources（它是 AutoCloseable）
        var dialect = com.cairn.spec.emit.SqlDialect.of(
                System.getenv().getOrDefault("CAIRN_JDBC_DIALECT", "postgresql"));
        String user = System.getenv().getOrDefault("CAIRN_JDBC_USER", "");
        String pass = System.getenv().getOrDefault("CAIRN_JDBC_PASSWORD", "");

        // 模型里每个 dataset 的 source 前缀都要有这个数据源，
        // 否则 /query 会在运行时才报「数据源没配置」。
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (var d : model.datasets().values()) {
            names.add(com.cairn.exec.DataSourceConfig.datasourceOf(d.source()));
        }
        var configs = names.stream()
                .map(n -> new com.cairn.exec.DataSourceConfig(n, dialect, url, user, pass, 8))
                .toList();
        System.err.println("[cairn] 数据源:" + names + "（" + dialect.name() + "，连接池 8）");
        return new com.cairn.exec.HikariPooledDataSources(configs);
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
                """);
    }
}
