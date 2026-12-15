package com.liusongbo.cairn.spec.cli;

import com.liusongbo.cairn.spec.model.Cardinality;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.ossie.OssieLoader;

import java.nio.file.Path;
import java.util.List;

/**
 * {@code cairn} 命令行。
 *
 * <p>M0 阶段只有两条命令:
 * <ul>
 *   <li>{@code load <file>} —— 校验模型能否加载,打印结构摘要</li>
 *   <li>{@code lint <file>} —— 找出会让查询被拒的配置缺失</li>
 * </ul>
 *
 * <p>退出码是约定的一部分:CI 里靠它判断成败。
 * <ul>
 *   <li>0 成功 / 无发现</li>
 *   <li>1 加载失败</li>
 *   <li>2 lint 发现问题</li>
 *   <li>64 用法错误</li>
 * </ul>
 */
public final class CairnCli {

    static final int OK = 0;
    static final int LOAD_FAILED = 1;
    static final int LINT_FOUND_ISSUES = 2;
    static final int USAGE = 64;

    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** 便于测试:不调用 System.exit。 */
    public static int run(String[] args) {
        if (args.length == 0) {
            printUsage();
            return USAGE;
        }
        String cmd = args[0];
        return switch (cmd) {
            case "load" -> cmdLoad(args);
            case "lint" -> cmdLint(args);
            case "plan" -> cmdPlan(args);
            case "-h", "--help", "help" -> {
                printUsage();
                yield OK;
            }
            default -> {
                System.err.println("未知命令:" + cmd);
                printUsage();
                yield USAGE;
            }
        };
    }

    private static int cmdLoad(String[] args) {
        if (args.length < 2) {
            System.err.println("用法:cairn load <model.yaml>");
            return USAGE;
        }
        SemanticModel m;
        try {
            m = OssieLoader.load(Path.of(args[1]));
        } catch (Exception e) {
            System.err.println("加载失败:" + e.getMessage());
            return LOAD_FAILED;
        }
        printSummary(m);
        return OK;
    }

    private static int cmdLint(String[] args) {
        if (args.length < 2) {
            System.err.println("用法:cairn lint <model.yaml>");
            return USAGE;
        }
        SemanticModel m;
        try {
            m = OssieLoader.load(Path.of(args[1]));
        } catch (Exception e) {
            System.err.println("加载失败:" + e.getMessage());
            return LOAD_FAILED;
        }

        List<ModelLint.Finding> findings = ModelLint.check(m);
        if (findings.isEmpty()) {
            System.out.println("模型体检通过:没有会让查询被拒的配置缺失。");
            return OK;
        }

        System.out.println("发现 " + findings.size() + " 处问题:");
        System.out.println();
        for (ModelLint.Finding f : findings) {
            System.out.println("  关系 " + f.relationship());
            System.out.println("    " + f.problem());
            if (f.suggested() != null) {
                System.out.println("    建议:" + f.suggested());
            }
            System.out.println();
        }
        System.out.println("补上 cardinality 后,依赖这些关系的查询才能被证明正确。");
        return LINT_FOUND_ISSUES;
    }

    /**
     * plan:把一次查询规划出来,打印计划或拒绝原因。
     *
     * <p>这是验证「拒绝策略」最直接的方式 —— 不用起服务,直接看某个查询
     * 会不会被拒、为什么。
     */
    private static int cmdPlan(String[] args) {
        if (args.length < 2) {
            System.err.println("用法:cairn plan <model.yaml> --metrics a,b [--by x,y] [--grain month]");
            return USAGE;
        }
        String metricsArg = null;
        String byArg = null;
        String grainArg = null;
        boolean showSql = false;
        String dialectArg = "postgresql";
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--metrics" -> metricsArg = i + 1 < args.length ? args[++i] : null;
                case "--by" -> byArg = i + 1 < args.length ? args[++i] : null;
                case "--grain" -> grainArg = i + 1 < args.length ? args[++i] : null;
                case "--sql" -> showSql = true;
                case "--dialect" -> dialectArg = i + 1 < args.length ? args[++i] : "postgresql";
                default -> {
                    System.err.println("未知参数:" + args[i]);
                    return USAGE;
                }
            }
        }
        if (metricsArg == null || metricsArg.isBlank()) {
            System.err.println("必须指定 --metrics");
            return USAGE;
        }

        SemanticModel m;
        try {
            m = OssieLoader.load(Path.of(args[1]));
        } catch (Exception e) {
            System.err.println("加载失败:" + e.getMessage());
            return LOAD_FAILED;
        }

        var query = new com.liusongbo.cairn.spec.ir.MetricQuery(
                splitCsv(metricsArg), splitCsv(byArg), List.of(),
                com.liusongbo.cairn.spec.ir.TimeGrain.parse(grainArg), null);

        var result = com.liusongbo.cairn.spec.plan.Planner.plan(m, query);

        if (result instanceof com.liusongbo.cairn.spec.plan.PlanningResult.Planned planned) {
            var plan = planned.plan();
            System.out.println("规划成功");
            System.out.println("  分治聚合:" + (plan.aggregateLocality() ? "是" : "否"));
            System.out.println("  时间粒度:" + plan.grain());
            System.out.println("  聚合单元:" + plan.units().size() + " 个");
            for (var u : plan.units()) {
                System.out.println("    - 事实表 " + u.factDataset()
                        + ", 指标 " + u.metrics().stream()
                                .map(com.liusongbo.cairn.spec.plan.QueryBinder.BoundMetric::name).toList());
            }
            if (!plan.joins().isEmpty()) {
                System.out.println("  join:");
                for (var j : plan.joins()) {
                    System.out.println("    " + j.from() + " -> " + j.to()
                            + " (" + j.cardinality() + ")");
                }
            }
            for (var w : planned.warnings()) {
                System.out.println("  注意:" + w.message());
            }
            if (showSql) {
                var rendered = com.liusongbo.cairn.spec.emit.SqlRenderer.render(
                        m, query, plan, com.liusongbo.cairn.spec.emit.SqlDialect.of(dialectArg));
                System.out.println();
                System.out.println("SQL (" + dialectArg + "):");
                System.out.println(rendered.sql());
                if (!rendered.params().isEmpty()) {
                    System.out.println();
                    System.out.println("参数:" + rendered.params());
                }
            }
            return OK;
        }

        var failure = (com.liusongbo.cairn.spec.plan.PlanningResult.Failure) result;
        System.out.println("拒绝");
        for (var d : failure.diagnostics()) {
            System.out.println("  [" + d.reason() + "] " + d.message());
        }
        if (!failure.alternatives().isEmpty()) {
            System.out.println();
            System.out.println("可选的替代方案:");
            for (var a : failure.alternatives()) {
                System.out.println("  - " + a.description() + ": " + a.metrics()
                        + (a.groupBy().isEmpty() ? "" : " 按 " + a.groupBy()));
            }
        }
        return LINT_FOUND_ISSUES;
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static void printSummary(SemanticModel m) {
        System.out.println("模型:" + m.name());
        System.out.println();

        System.out.println("数据集(" + m.datasets().size() + "):");
        for (var d : m.datasets().values()) {
            String kindLabel = switch (d.kind()) {
                case FACT -> "事实";
                case DIMENSION -> "维度";
                case UNKNOWN -> "未定";
            };
            System.out.printf("  %-24s %-6s %-32s %d 个字段%n",
                    d.name(), kindLabel, d.source(), d.fields().size());
        }
        System.out.println();

        System.out.println("指标(" + m.metrics().size() + "):");
        for (var mt : m.metrics().values()) {
            String scope = mt.isDatasetScoped() ? mt.owner() : "模型级";
            System.out.printf("  %-24s %-16s %s%n", mt.name(), scope, mt.expression());
        }
        System.out.println();

        long declared = m.datasets().values().stream()
                .flatMap(d -> m.joinGraph().edgesFrom(d.name()).stream())
                .filter(e -> e.effective() != Cardinality.UNKNOWN)
                .count();
        System.out.println("关系:" + countRelationships(m) + " 条,其中 " + declared / 2 + " 条声明了基数");
    }

    private static int countRelationships(SemanticModel m) {
        return (int) m.datasets().values().stream()
                .flatMap(d -> m.joinGraph().edgesFrom(d.name()).stream())
                .map(e -> e.relationship().name())
                .distinct()
                .count();
    }

    private static void printUsage() {
        System.out.println("""
                cairn —— 只输出可证明正确的数字的语义层

                用法:
                  cairn load <model.yaml>   校验模型并打印结构摘要
                  cairn lint <model.yaml>   找出会让查询被拒的配置缺失
                  cairn plan <model.yaml> --metrics a,b [--by x,y] [--grain month]
                                             [--sql] [--dialect mysql|postgresql|doris]
                                            规划查询,打印计划或拒绝原因

                退出码:
                  0  成功
                  1  加载失败
                  2  lint 发现问题
                  64 用法错误
                """);
    }
}
