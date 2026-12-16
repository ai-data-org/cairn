package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.web.config.CairnConfig;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.config.ModelStore;
import com.liusongbo.cairn.web.config.StoreBackedProvider;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import io.modelcontextprotocol.json.McpJsonMapper;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * MCP server 入口。
 *
 * <pre>
 *   cairn mcp --model examples/minimal.yaml
 *   cairn mcp --store          # 模型来自配置库（与配置台同一份）
 * </pre>
 *
 * <h2>stdout 的纪律</h2>
 *
 * <p>stdio 传输下 stdout 是协议通道。<b>任何一行非 JSON-RPC 输出都会让
 * 客户端报 parse error 并断开。</b> 这里做两件事：
 *
 * <ol>
 *   <li>logback 配置整体写 stderr（{@code logback.xml}）</li>
 *   <li>连 {@code usage()} 都写 stderr —— 否则客户端会把它当协议消息</li>
 * </ol>
 *
 * <h2>没配数据源时仍然可用</h2>
 *
 * <p>{@code query_metrics} 会返回「只编译、未执行」加 SQL。
 * 这比拒绝启动好：agent 仍然能通过编译结果告诉用户「这个查询是安全的」，
 * 而且运维可以先接进来，再补数据源。
 */
public final class Main {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) throws Exception {
        Path modelFile = null;
        boolean storeMode = false;
        boolean open = false;
        // 从 0 开始：类就是入口，没有子命令前缀。
        // `cairn mcp` 里的 "mcp" 由 bin 脚本剥掉。
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--model" -> {
                    if (i + 1 >= args.length) {
                        fail("--model 缺参数");
                    }
                    modelFile = Path.of(args[++i]);
                }
                case "--store" -> storeMode = true;
                case "--open" -> open = true;
                default -> fail("未知参数：" + args[i]);
            }
        }
        if (!storeMode && modelFile == null) {
            fail("需要 --model <file> 或 --store");
        }

        CairnProperties props = CairnConfig.load();
        // ModelStore 持有连接，进程生命周期内需要它
        ModelStore store = storeMode ? CairnConfig.openStore(props.store()) : null;
        if (storeMode && store == null) {
            fail("--store 模式需要配置库（cairn.store.jdbc.url / CAIRN_STORE_JDBC_URL）");
        }

        SemanticModel model;
        if (store != null) {
            // 配置库模式下取「default」当前发布的版本。
            // 没有发布版本是正常状态 —— 明确报错，不静默用草稿（ADR-0010）。
            model = new StoreBackedProvider(store).current("default")
                    .orElseThrow(() -> new IllegalStateException(
                            "模型「default」没有已发布的版本，无法提供 MCP 服务。"
                                    + "请先在配置台发布一个版本。"));
        } else {
            model = OssieLoader.load(modelFile);
        }

        var ontology = CairnConfig.activeOntology(store, props).ontology();
        SqlDialect dialect = props.jdbcDialect();

        AccessPolicy policy;
        if (open) {
            policy = Policies.open();
            log.warn("--open 使用全放行策略，仅适用于本地开发。");
        } else {
            // 与 serve 一致：默认全拒。MCP 是本地可信通道，但「默认放行」
            // 会让一次误配置变成一次越权，所以仍然要求显式 --open。
            policy = Policies.denyAll();
            log.warn("使用默认的全拒策略：所有查询都会返回 FORBIDDEN。本地试用请加 --open。");
        }

        DataSources sources = props.dataSources();
        QueryRunner runner = sources.isEmpty() ? null : new QueryRunner(sources);
        if (runner == null) {
            log.warn("未配置数据源（cairn.jdbc.url / CAIRN_JDBC_URL），query_metrics 只生成 SQL 不执行。");
        }

        log.info("MCP 模型 {}（{} 张表 / {} 个指标），方言 {}",
                model.name(), model.datasets().size(), model.metrics().size(),
                dialect.name());

        var tools = new CairnTools(model, policy, dialect, ontology, runner);
        var server = new CairnMcpServer(tools);

        McpJsonMapper jsonMapper = CairnMcpJson.mapper();

        // 监听 stdin 的 EOF 作为「客户端断开」信号。
        // 不用线程名/轮询去猜 SDK 内部状态 —— 那是实现细节，会随版本变。
        var eof = new EofSignalingInputStream(System.in);
        var mcp = server.start(eof, System.out, jsonMapper);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> closeQuietly(sources, store)));

        // 客户端断开（stdin EOF）后退出。给一个很长的上限只是为了让
        // 进程不会因为 latch 永远不触发而挂死 —— 那不是预期路径。
        if (!eof.awaitEof(365, TimeUnit.DAYS)) {
            log.warn("等待 stdin 关闭超时，主动退出");
        }

        mcp.closeGracefully();
        closeQuietly(sources, store);
    }

    private static void closeQuietly(DataSources sources, ModelStore store) {
        try {
            if (sources instanceof AutoCloseable c) {
                c.close();
            }
        } catch (Exception e) {
            log.warn("关闭连接池失败：{}", e.getMessage());
        }
        try {
            if (store != null) {
                store.connection().close();
            }
        } catch (Exception e) {
            log.warn("关闭配置库连接失败：{}", e.getMessage());
        }
    }

    /**
     * 在输入流读到 EOF 时放行一个 latch。
     *
     * <p>为什么需要它：MCP 的 stdio provider 在读线程遇到 EOF 后会关闭
     * session，但**没有对外暴露「连接已断开」的回调**。主线程如果不主动
     * 等，就会立刻退出（进程结束 → 客户端看到的是一次瞬间断连）。
     *
     * <p>在输入流这一层监听 EOF 是唯一不依赖 SDK 内部实现的办法：
     * EOF 的语义就是「客户端不再发送任何东西」，与传输层实现无关。
     */
    static final class EofSignalingInputStream extends FilterInputStream {

        private final CountDownLatch eof = new CountDownLatch(1);

        EofSignalingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b == -1) {
                eof.countDown();
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n == -1) {
                eof.countDown();
            }
            return n;
        }

        /** 等到 EOF。返回 false 表示超时。 */
        boolean awaitEof(long timeout, TimeUnit unit) throws InterruptedException {
            return eof.await(timeout, unit);
        }

        /** 测试用：是否已见 EOF。 */
        boolean eofSeen() {
            return eof.getCount() == 0;
        }
    }

    private static void usage() {
        // stderr，不是 stdout —— 见类注释「stdout 的纪律」
        System.err.println("""
                cairn mcp —— 把语义层暴露给 AI agent（MCP stdio）

                用法:
                  cairn mcp --model <model.yaml> [--open]
                  cairn mcp --store [--open]

                  --model   从文件加载模型
                  --store   从配置库加载「default」当前发布的版本
                  --open    全放行策略（仅本地开发）。不加则默认全拒。

                环境变量:
                  CAIRN_JDBC_URL / USER / PASSWORD / DIALECT
                            业务库。配了 query_metrics 才会执行
                  CAIRN_STORE_JDBC_URL / USER / PASSWORD
                            配置库（--store 模式）
                  CAIRN_ONTOLOGY_FILE
                            本体文件（配置库里没有已发布本体时用这个）
                """);
    }

    private static void fail(String message) {
        log.error(message);
        System.err.println(message);
        System.exit(64);
    }
}
