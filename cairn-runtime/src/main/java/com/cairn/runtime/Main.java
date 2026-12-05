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
        var sources = dataSourcesFromEnv(model);
        var runner = sources.isEmpty() ? null
                : new com.cairn.exec.QueryRunner(sources);
        if (runner == null) {
            System.err.println("[cairn] 未配置数据源（CAIRN_JDBC_URL），"
                    + "/query 将返回 503，只能用 /compile。");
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

        CairnServer.start(port, model, policy, runner);
        // 不退出主线程 —— HttpServer 的线程池需要进程存活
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
                .map(n -> new com.cairn.exec.DataSourceConfig(n, dialect, url, user, pass, 4))
                .toList();
        System.err.println("[cairn] 数据源:" + names + "（" + dialect.name() + "）");
        return new com.cairn.exec.DataSources(configs);
    }

    private static void usage() {
        System.out.println("""
                cairn —— 只输出可证明正确的数字的语义层

                用法:
                  cairn serve <model.yaml> [--port 8080] [--open]

                  --open   全放行策略（仅本地开发）。不加则默认全拒。
                """);
    }
}
