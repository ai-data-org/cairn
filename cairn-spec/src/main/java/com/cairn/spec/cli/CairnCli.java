package com.cairn.spec.cli;

import com.cairn.spec.model.Cardinality;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.ossie.ModelLint;
import com.cairn.spec.ossie.OssieLoader;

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

                退出码:
                  0  成功
                  1  加载失败
                  2  lint 发现问题
                  64 用法错误
                """);
    }
}
