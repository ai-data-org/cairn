package com.liusongbo.cairn.web.util;

import com.liusongbo.cairn.spec.model.ClosureTable;
import com.liusongbo.cairn.spec.model.Relationship;
import com.liusongbo.cairn.spec.model.SemanticModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import com.liusongbo.cairn.web.http.Result;

/**
 * 校验闭包表**真的**是一张展开完整的闭包表，而不只是「一张有那两列的表」。
 *
 * <h2>为什么要查，而不是信任声明</h2>
 *
 * <p>闭包表是一份**冗余索引**，由外部作业维护。它最危险的失效方式不是报错，
 * 而是内容不完整：
 *
 * <ul>
 *   <li><b>缺自反行</b>（{@code (n, n)}）：筛一个叶子节点得到空集。
 *       用户看到「这个部门下面没有数据」，而它明明花了 10 元</li>
 *   <li><b>只存直接父子</b>：更深层的祖孙关系查不到。结果小一整截，
 *       不报错，只是数字偏小</li>
 *   <li><b>刷新落后</b>：新增的部门根本不在闭包表里，怎么筛都查不到</li>
 * </ul>
 *
 * <p>三种都会产出「合法 SQL + 偏小的数字」。那正是这个项目存在的理由所针对的
 * 失败模式，所以发布前必须探一次。
 *
 * <h2>探什么（三条，都能在一条 SQL 里问出来）</h2>
 *
 * <ol>
 *   <li><b>表在不在</b>、两列在不在 —— 不在就是配置错误</li>
 *   <li><b>覆盖够不够</b>：节点表里有、闭包表里一行都没有的节点</li>
 *   <li><b>自反行缺不缺</b>：进过闭包表、但缺 {@code (n, n)} 的节点</li>
 * </ol>
 *
 * <p>刻意**不去验证「闭包是否完整」**（即每条真实的祖孙链都有行）——
 * 那需要递归地把闭包表和父子关系算一遍，等于用另一个实现给这个实现做裁判，
 * 而那个实现同样可能写错。这里只验能被独立判定的性质。
 * 完整的验证靠差分测试（{@code HierarchyDifferentialTest}）。
 *
 * <h2>连不上就跳过，并说清楚跳过</h2>
 *
 * <p>与 {@link TableExistenceCheck} 同一个立场：发布只写配置库。
 * 把「连不上业务库」当成「闭包表坏了」会把一次正常发布卡在无关的问题上。
 */
public final class ClosureTableCheck {

    private static final Logger log = LoggerFactory.getLogger(ClosureTableCheck.class);

    private ClosureTableCheck() {
    }

    /**
     * @param skipped 是否跳过（没连接 / 查询失败）
     * @param reason  跳过原因，给人看
     * @param problems 具体问题，每条都要能指向怎么修
     */
    public record Result(boolean skipped, String reason, List<Problem> problems) {
        public Result {
            problems = problems == null ? List.of() : List.copyOf(problems);
        }

        public boolean ok() {
            return problems.isEmpty();
        }

        public static Result skip(String reason) {
            return new Result(true, reason, List.of());
        }

        public static Result pass() {
            return new Result(false, null, List.of());
        }
    }

    /**
     * 一条问题。
     *
     * @param relationship 哪条层级关系
     * @param kind         MISSING_TABLE / MISSING_REFLEXIVE / UNCOVERED
     * @param detail       具体信息（缺了哪些节点，最多列几个）
     * @param fix          怎么修
     */
    public record Problem(String relationship, Kind kind, String detail, String fix) {
        public enum Kind {
            /** 闭包表不存在，或没有声明的列。 */
            MISSING_TABLE,
            /** 缺自反行：节点在，但闭包表里没有 (n, n)。 */
            MISSING_REFLEXIVE,
            /** 节点表里有、闭包表里完全没有的节点。 */
            UNCOVERED
        }
    }

    /** 明细里最多列几个节点。列表太长会把界面撑爆，而前几个已经足够定位。 */
    private static final int MAX_SAMPLE = 5;

    public static Result check(SemanticModel model, Connection conn) {
        if (model == null) {
            return Result.pass();
        }
        return checkDatasets(model, model.datasets().values(), conn);
    }

    /**
     * 只校验落在给定节点表上的闭包表。
     *
     * <p>分批的理由与 {@code TableExistenceCheck} 相同：模型可以跨多个数据源，
     * 一张连接只看得见自己那个库。拿 A 库的连接去查 B 库的闭包表，
     * 会把存在的表报成「查不了」—— 那会拦下一次本来没问题的发布。
     */
    public static Result checkDatasets(SemanticModel model,
                                       java.util.Collection<com.liusongbo.cairn.spec.model.Dataset> datasets,
                                       Connection conn) {
        if (conn == null) {
            return Result.skip("没有可用的业务库连接，无法校验闭包表");
        }
        if (model == null || datasets == null) {
            return Result.pass();
        }
        java.util.Set<String> names = new java.util.HashSet<>();
        for (var d : datasets) {
            names.add(d.name());
        }
        List<Problem> problems = new ArrayList<>();
        for (Relationship rel : model.relationships()) {
            if (!rel.hasClosure()) {
                continue;
            }
            // 闭包表挂在节点表上 —— 节点表不在这一批就跳过，
            // 换那张库的连接时再验
            if (!names.contains(rel.to())) {
                continue;
            }
            var ds = model.dataset(rel.to()).orElse(null);
            if (ds == null) {
                continue;
            }
            try {
                problems.addAll(checkOne(rel, ds, conn));
            } catch (SQLException e) {
                // 查询失败不能判「闭包表坏了」，但也不能假装验过
                log.warn("校验闭包表「{}」时出错：{}", rel.closure().table(), e.getMessage());
                return Result.skip("查询闭包表失败：" + e.getMessage()
                        + "（这不代表它有问题，只代表没法确认）");
            }
        }
        return new Result(false, null, problems);
    }

    private static List<Problem> checkOne(Relationship rel, com.liusongbo.cairn.spec.model.Dataset ds,
                                          Connection conn) throws SQLException {
        List<Problem> out = new ArrayList<>();
        ClosureTable ct = rel.closure();
        String keyCol = rel.toFields().get(0);

        // ① 表与列在不在。用一条会同时引用两列的查询 —— 表不存在、列不存在
        // 都会在这里失败，而失败信息里就带着是哪一项。
        try (var ps = conn.prepareStatement(
                "SELECT " + quote(ct.ancestorColumn()) + ", " + quote(ct.descendantColumn())
                        + " FROM " + ct.table() + " WHERE 1 = 0")) {
            ps.executeQuery().close();
        } catch (SQLException e) {
            out.add(new Problem(rel.name(), Problem.Kind.MISSING_TABLE,
                    "闭包表「" + ct.table() + "」查不了：" + oneLine(e.getMessage()),
                    "确认这张表存在、且有两列 " + ct.ancestorColumn() + " / "
                            + ct.descendantColumn() + "；或修正关系上的 closure 声明"));
            return out;
        }

        // ② 覆盖。节点表里有、闭包表里一行都没有的节点 —— 通常是刷新作业
        // 落后。先算这一项：这些节点同时也「缺自反行」，但根因不同，
        // 报告成缺自反行会把人引去修错地方。
        String uncovered = "SELECT n." + quote(keyCol) + " AS k"
                + " FROM " + ds.source() + " n"
                + " WHERE NOT EXISTS (SELECT 1 FROM " + ct.table() + " c"
                + " WHERE c." + quote(ct.ancestorColumn()) + " = n." + quote(keyCol)
                + " OR c." + quote(ct.descendantColumn()) + " = n." + quote(keyCol) + ")";
        List<String> uncoveredNodes = sample(conn, uncovered);
        if (!uncoveredNodes.isEmpty()) {
            out.add(new Problem(rel.name(), Problem.Kind.UNCOVERED,
                    "这些节点完全没进闭包表：" + String.join("、", uncoveredNodes)
                            + "。按层级筛到它们时查不到任何东西",
                    "重跑闭包表刷新作业；并确认新节点写入时会触发刷新"));
        }

        // ③ 自反行。节点表里有、闭包表里没有 (n, n) 的节点。
        //
        // 用 LEFT JOIN 而不是 NOT IN：后者在节点表很大时会退化成
        // 逐行扫描，而且 NULL 的处理容易写错（NOT IN + NULL = 永远空）。
        //
        // 已经整行缺席的节点在上一步报过了，这里排掉，免得同一个节点
        // 被说两遍、修的人不知道先动哪一处。
        String sql = "SELECT n." + quote(keyCol) + " AS k"
                + " FROM " + ds.source() + " n"
                + " LEFT JOIN " + ct.table() + " c"
                + " ON c." + quote(ct.ancestorColumn()) + " = n." + quote(keyCol)
                + " AND c." + quote(ct.descendantColumn()) + " = n." + quote(keyCol)
                + " WHERE c." + quote(ct.ancestorColumn()) + " IS NULL"
                + " AND EXISTS (SELECT 1 FROM " + ct.table() + " e"
                + " WHERE e." + quote(ct.ancestorColumn()) + " = n." + quote(keyCol)
                + " OR e." + quote(ct.descendantColumn()) + " = n." + quote(keyCol) + ")";
        List<String> missingReflexive = sample(conn, sql);
        if (!missingReflexive.isEmpty()) {
            out.add(new Problem(rel.name(), Problem.Kind.MISSING_REFLEXIVE,
                    "闭包表里缺自反行的节点：" + String.join("、", missingReflexive)
                            + "。少了它们，按层级筛到这些节点时结果是空集 —— "
                            + "而「这个节点下面没数据」和「这个节点自己是空」是两个结论",
                    "刷新闭包表，补上 (" + ct.ancestorColumn() + " = "
                            + ct.descendantColumn() + " = 节点自己) 这种自反行"));
        }
        return out;
    }

    /** 取最多 {@link #MAX_SAMPLE} 个节点。 */
    private static List<String> sample(Connection conn, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (var ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next() && out.size() < MAX_SAMPLE) {
                out.add(String.valueOf(rs.getObject(1)));
            }
        }
        return out;
    }

    /**
     * 标识符加引号。
     *
     * <p>这里的名字**来自模型文档**（closure.table / 列名），不是用户输入，
     * 但仍按标识符规范处理：只允许「点分隔的普通标识符」，其余一律原样拒绝。
     * 拼 SQL 的地方不该有「我信任这个字符串」这种假设。
     */
    private static String quote(String identifier) {
        for (String part : identifier.split("\\.")) {
            if (!part.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException(
                        "闭包表标识符不合法：" + identifier + "（只允许字母、数字、下划线）");
            }
        }
        return identifier;
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.split("\n")[0];
    }
}
