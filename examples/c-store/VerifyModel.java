// ============================================================================
// 便利店模型的端到端校验
//
// 不依赖配置台：直接加载模型 → 编译 → 在真库上执行 → 核对业务含义。
//
//   javac -cp "<spec cp>" -d /tmp/cstore examples/c-store/VerifyModel.java
//   java  -cp "<spec cp>:/tmp/cstore" VerifyModel examples/c-store/04-model.yaml
//
// 检查的十组事项：
//   ①  基础汇总能编译、能执行，数字与直写 SQL 一致
//   ②  组织层级筛选：筛「上海大区」自动含其下的门店
//   ③  品类层级筛选
//   ④  客单价按门店分组 = 单量口径
//   ⑤  不可加指标按品类分组的证据包提示与跨组相加量化
//   ⑥  单日库存快照
//   ⑦  成本口径 = 标准成本
//   ⑧  退款记负数行，净销售额自动对冲
//   ⑨  营业日 = DATE(line_time)
//   ⑩  鲜食判定 = 品类树 ∪ 保质期
// ============================================================================

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

public final class VerifyModel {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        SemanticModel model = OssieLoader.load(Path.of(args[0]));
        String url = System.getenv().getOrDefault("CAIRN_JDBC_URL",
                "jdbc:mysql://127.0.0.1:3306/cairn_cstore?allowPublicKeyRetrieval=true&useSSL=false");
        String user = System.getenv().getOrDefault("CAIRN_JDBC_USER", "root");
        String pw = System.getenv().getOrDefault("CAIRN_JDBC_PASSWORD", "root");

        try (Connection conn = DriverManager.getConnection(url, user, pw)) {
            // ① 基础汇总
            var r1 = compile(model, "net_sales");
            check("① 基础汇总能编译", r1 instanceof CompileResult.Compiled);
            if (r1 instanceof CompileResult.Compiled c1) {
                double got = scalar(conn, c1.sql(), c1.params());
                double want = scalar(conn, "SELECT SUM(net_amount) FROM fact_sales_line", List.of());
                check("① 汇总数字与直写 SQL 一致（" + round(got) + " vs " + round(want) + "）",
                        Math.abs(got - want) < 0.01);
            }

            // ② 组织层级：筛上海大区（R0101）应含其下 3 家门店
            var q2 = new MetricQuery(List.of("net_sales"), List.of("stores.store_id"),
                    List.of(new Filter("stores.org_id", Filter.Operator.IN_SUBTREE,
                            new Filter.Value.Hierarchy("OrgUnit", Filter.Value.text("R0101")))),
                    TimeGrain.DAY, null);
            var r2 = compile(model, q2);
            check("② 组织层级筛选能编译", r2 instanceof CompileResult.Compiled);
            if (r2 instanceof CompileResult.Compiled c2) {
                List<String> stores = strings(conn, c2.sql(), c2.params(), 1);
                check("② 上海大区展开出 3 家门店（实际 " + stores + "）",
                        stores.size() == 3 && stores.contains("S001") && stores.contains("S003"));
                double viaCairn = sumFirstColumn(conn, c2.sql(), c2.params());
                double viaSql = scalar(conn, """
                        SELECT SUM(net_amount) FROM fact_sales_line
                        WHERE store_id IN ('S001','S002','S003')""", List.of());
                check("② 层级筛选的数字等于手写 IN 三家店（" + round(viaCairn)
                                + " vs " + round(viaSql) + "）",
                        Math.abs(viaCairn - viaSql) < 0.01);
            }

            // ③ 品类层级：筛「鲜食」（C01）应含三个子类
            var q3 = new MetricQuery(List.of("units_sold"), List.of("categories.category_id"),
                    List.of(new Filter("products.category_id", Filter.Operator.IN_SUBTREE,
                            new Filter.Value.Hierarchy("Category", Filter.Value.text("C01")))),
                    TimeGrain.DAY, null);
            var r3 = compile(model, q3);
            check("③ 品类层级筛选能编译", r3 instanceof CompileResult.Compiled);
            if (r3 instanceof CompileResult.Compiled c3) {
                List<String> cats = strings(conn, c3.sql(), c3.params(), 1);
                check("③ 鲜食展开出 3 个子类（实际 " + cats + "）",
                        cats.size() == 3 && cats.contains("C011") && cats.contains("C013"));
            }

            // ④ 客单价按门店分组
            var q4 = new MetricQuery(List.of("avg_ticket"), List.of("stores.store_name"),
                    List.of(), TimeGrain.DAY, null);
            var r4 = compile(model, q4);
            check("④ 客单价按门店分组能编译", r4 instanceof CompileResult.Compiled);
            if (r4 instanceof CompileResult.Compiled c4) {
                // 按店名配对比较 —— 两边的行顺序不保证一致（库不保证分组输出顺序），
                // 按下标逐行比会把顺序差异当成数值差异。
                var got = byName(conn, c4.sql(), c4.params());
                var want = byName(conn, """
                        SELECT s.store_name, SUM(f.net_amount) / COUNT(DISTINCT f.transaction_no)
                        FROM fact_sales_line f JOIN dim_store s ON s.store_id = f.store_id
                        GROUP BY s.store_name""", List.of());
                check("④ 每家店的客单价与手算一致（" + got.size() + " 家店）", closeEnough(got, want));
            }

            // ⑤ 不可加指标按品类分组
            //
            // Cairn 的策略是「不拒绝单表内按维度分组的不可加指标」——
            // 那个值本身是算对的（每个品类各自的去重票数），错的是
            // 把它跨组相加。所以这里验两件事：
            //   a) 能编译，并且证据包明确点出「不可加、不能跨组加」
            //   b) 跨组相加确实会虚高（用真库量化，证明这条提示不是空话）
            var q5 = new MetricQuery(List.of("basket_count"), List.of("categories.category_id"),
                    List.of(), TimeGrain.DAY, null);
            var r5 = compile(model, q5);
            boolean warned = r5 instanceof CompileResult.Compiled c5
                    && c5.evidence().checks().stream()
                            .anyMatch(k -> k.name().equals("additive") && !k.ok()
                                    && k.detail().contains("不能跨组相加"));
            check("⑤ 单数按品类分组时证据包点明「不能跨组相加」", warned);

            if (r5 instanceof CompileResult.Compiled c5) {
                var perCat = groupScalars(conn, c5.sql(), c5.params());
                double sumOfGroups = perCat.stream().mapToDouble(Double::doubleValue).sum();
                double trueCount = scalar(conn,
                        "SELECT COUNT(DISTINCT transaction_no) FROM fact_sales_line", List.of());
                check(String.format(
                        "⑤ 跨组相加确实虚高：各组之和 %.0f > 真实票数 %.0f（+%.0f%%）",
                        sumOfGroups, trueCount,
                        (sumOfGroups - trueCount) / trueCount * 100),
                        sumOfGroups > trueCount * 1.1);
            }

            // ⑥ 库存是日快照：单日查询可用
            var q6 = new MetricQuery(List.of("on_hand_units"), List.of("stores.store_name"),
                    List.of(new Filter("inventory.snap_date", Filter.Operator.EQ,
                            Filter.Value.text("2024-06-30"))),
                    TimeGrain.DAY, null);
            var r6 = compile(model, q6);
            check("⑥ 单日库存能编译", r6 instanceof CompileResult.Compiled);
            if (r6 instanceof CompileResult.Compiled c6) {
                var got = byName(conn, c6.sql(), c6.params());
                var want = byName(conn, """
                        SELECT s.store_name, SUM(f.on_hand_qty)
                        FROM fact_inventory_daily f JOIN dim_store s ON s.store_id = f.store_id
                        WHERE f.snap_date = '2024-06-30'
                        GROUP BY s.store_name""", List.of());
                check("⑥ 每家店的单日库存与手算一致（" + got.size() + " 家店）", closeEnough(got, want));
            }

            // ⑦ 口径核对：标准成本
            //
            // 标准成本与售价、折扣无关。验法：同一天的销售额在打折不折扣
            // 两种情形下成本应完全相同 —— 用「全部行」与「无折扣行」对比
            // 就能看出成本是否被折扣带跑。
            double cogsAll = scalar(conn, "SELECT SUM(cost_amount) FROM fact_sales_line", List.of());
            double cogsByStd = scalar(conn, """
                    SELECT SUM(f.qty * p.standard_cost)
                    FROM fact_sales_line f JOIN dim_product p USING(product_id)""", List.of());
            check(String.format("⑦ 成本按标准成本计（存 %.2f vs 标准成本算 %.2f）", cogsAll, cogsByStd),
                    Math.abs(cogsAll - cogsByStd) < 1.0);

            // ⑧ 口径核对：退款是负数行
            double netAll = scalar(conn, "SELECT SUM(net_amount) FROM fact_sales_line", List.of());
            double netSales = scalar(conn,
                    "SELECT SUM(net_amount) FROM fact_sales_line WHERE is_return = 0", List.of());
            double returnAmt = scalar(conn,
                    "SELECT SUM(net_amount) FROM fact_sales_line WHERE is_return = 1", List.of());
            check("⑧ 退款以负数行存在（退款合计 " + round(returnAmt) + " 为负）", returnAmt < 0);
            check("⑧ 净销售额自动对冲（" + round(netSales) + " + " + round(returnAmt)
                            + " = " + round(netAll) + "）",
                    Math.abs(netSales + returnAmt - netAll) < 0.01);
            var qRet = new MetricQuery(List.of("net_sales", "return_amount"), List.of(),
                    List.of(), TimeGrain.MONTH, null);
            var rRet = compile(model, qRet);
            check("⑧ 退款金额指标能编译", rRet instanceof CompileResult.Compiled);
            if (rRet instanceof CompileResult.Compiled cRet) {
                // 这条查询有两列（net_sales、return_amount），取第二列
                var retVals = lastColumn(conn, cRet.sql(), cRet.params());
                double got = retVals.isEmpty() ? 0 : retVals.get(0);
                check("⑧ return_amount 与手算一致（" + round(got) + " vs " + round(returnAmt) + "）",
                        Math.abs(got - returnAmt) < 0.01);
            }

            // ⑨ 口径核对：营业日 = DATE(line_time)
            double mismatch = scalar(conn, """
                    SELECT COUNT(*) FROM fact_sales_line WHERE biz_date <> DATE(line_time)""",
                    List.of());
            check("⑨ 营业日等于售出时刻的自然日（不一致 " + (long) mismatch + " 行）", mismatch == 0);

            // ⑩ 口径核对：鲜食双判定（品类树下 或 保质期 <= 48h）
            double freshFlagged = scalar(conn,
                    "SELECT COUNT(*) FROM dim_product WHERE is_fresh = 1", List.of());
            double freshByRule = scalar(conn, """
                    SELECT COUNT(*) FROM dim_product p
                    WHERE p.category_id IN (
                            SELECT descendant_id FROM dim_category_closure
                            WHERE ancestor_id = 'C01')
                       OR (p.shelf_life_hours IS NOT NULL AND p.shelf_life_hours <= 48)""",
                    List.of());
            check("⑩ 鲜食标记与「品类树 ∪ 保质期」口径一致（" + (long) freshFlagged
                            + " vs " + (long) freshByRule + "）",
                    Math.abs(freshFlagged - freshByRule) < 0.5);
        }

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) {
            System.exit(1);
        }
    }

    private static CompileResult compile(SemanticModel model, String metric) {
        return Cairn.compile(model, MetricQuery.of(metric), SqlDialect.MYSQL,
                Policies.open(), Principal.anonymous());
    }

    /** 统一走 open 策略 —— 这份校验只看编译结果，不验权限。 */
    private static CompileResult compile(SemanticModel model, MetricQuery q) {
        return Cairn.compile(model, q, SqlDialect.MYSQL, Policies.open(), Principal.anonymous());
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ✓ " : "  ✗ ") + what);
        if (ok) {
            pass++;
        } else {
            fail++;
        }
    }

    private static double scalar(Connection c, String sql, List<Object> params) throws Exception {
        try (var ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getDouble(1) : 0;
            }
        }
    }

    /**
     * 从一个两列的 SELECT 里取出第二列（指标表达式），拼成单值查询。
     * 用于把 Cairn 渲染出的表达式直接拿到库里求值 —— 这样比的是
     * **同一个表达式**，不是两段人写的 SQL。
     */
    private static String returnColumn(String sql) {
        String flat = sql.replace("\n", " ");
        int from = flat.toUpperCase().indexOf(" FROM ");
        String select = from < 0 ? flat : flat.substring(0, from);
        // 去掉开头的 SELECT
        select = select.replaceFirst("(?i)^\\s*SELECT\\s+", "");
        // 两列时取第二列
        java.util.List<String> parts = splitTopLevel(select);
        String expr = parts.get(parts.size() - 1);
        int as = expr.toUpperCase().lastIndexOf(" AS ");
        return as >= 0 ? expr.substring(0, as) : expr;
    }

    private static java.util.List<String> splitTopLevel(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '(') depth++;
            if (c == ')') depth--;
            if (c == ',' && depth == 0) {
                out.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString().trim());
        return out;
    }

    /** 取查询结果的最后一列，按行返回。 */
    private static List<Double> lastColumn(Connection c, String sql, List<Object> params)
            throws Exception {
        return groupScalars(c, sql, params);
    }

    /** 取查询结果最后一列，按行返回。 */
    private static List<Double> groupScalars(Connection c, String sql, List<Object> params)
            throws Exception {
        try (var ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                int col = rs.getMetaData().getColumnCount();
                List<Double> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getDouble(col));
                }
                return out;
            }
        }
    }

    /** 取「名字 → 指标值」，忽略行的顺序。 */
    private static java.util.Map<String, Double> byName(Connection c, String sql, List<Object> params)
            throws Exception {
        try (var ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                int col = rs.getMetaData().getColumnCount();
                var out = new java.util.LinkedHashMap<String, Double>();
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getDouble(col));
                }
                return out;
            }
        }
    }

    private static boolean closeEnough(java.util.Map<String, Double> got,
                                       java.util.Map<String, Double> want) {
        if (got.isEmpty() || !got.keySet().equals(want.keySet())) {
            System.out.println("      键不一致: " + got.keySet() + " vs " + want.keySet());
            return false;
        }
        for (var e : got.entrySet()) {
            double w = want.get(e.getKey());
            if (Math.abs(e.getValue() - w) >= 0.01) {
                System.out.printf("      %s: Cairn=%.2f 手算=%.2f%n", e.getKey(), e.getValue(), w);
                return false;
            }
        }
        return true;
    }

    private static double sumFirstColumn(Connection c, String sql, List<Object> params) throws Exception {
        try (var ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                double s = 0;
                while (rs.next()) {
                    s += rs.getDouble(rs.getMetaData().getColumnCount());
                }
                return s;
            }
        }
    }

    private static List<String> strings(Connection c, String sql, List<Object> params, int col)
            throws Exception {
        try (var ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(col));
                }
                return out;
            }
        }
    }

    private static void bind(java.sql.PreparedStatement ps, List<Object> params) throws Exception {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    private static String round(double d) {
        return String.format("%.2f", d);
    }

    private VerifyModel() {
    }
}
