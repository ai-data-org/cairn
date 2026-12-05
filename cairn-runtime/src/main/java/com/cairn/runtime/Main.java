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

        var policy = open ? Policies.open() : Policies.denyAll();
        if (open) {
            System.err.println("[cairn] 注意：--open 使用全放行策略，仅适用于本地开发。");
        } else {
            System.err.println("[cairn] 使用默认的全拒策略。要放行需要自己实现 AccessPolicy 并改这里。");
        }

        System.err.println("[cairn] 模型:" + model.name()
                + "（" + model.datasets().size() + " 张表 / "
                + model.metrics().size() + " 个指标）");

        CairnServer.start(port, model, policy);
        // 不退出主线程 —— HttpServer 的线程池需要进程存活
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
