package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.OrderBy;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.ir.TimeRange;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.tool.Lineage;
import com.liusongbo.cairn.spec.tool.Toolbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 工具的**实现**，与协议层分离。
 *
 * <h2>为什么和 MCP 协议层分开</h2>
 *
 * <p>这一层是纯逻辑：输入 JSON 形状的参数，输出 JSON 形状的结果。
 * 它不知道 MCP 的 JSON-RPC、stdio、session —— 所以可以脱开协议
 * 直接做单元测试，而协议层的问题（序列化、传输、并发）也只会在协议层。
 *
 * <p>这个项目上一个教训正是耦合的反面：<b>测试看着绿，实际没验到</b>。
 * 把工具逻辑与传输层混在一起，就只能靠起一个真进程来测，
 * 而那种测试慢、脆、报错难看。分开之后，每个工具的边界条件
 * 都能在毫秒级用例里穷举。
 *
 * <h2>身份</h2>
 *
 * <p>标准输入是本地可信通道（客户端就是发起方），所以 MCP 模式下
 * 默认用 {@link Principal#anonymous()}。若部署方需要区分身份，
 * 由外层（网关或客户端配置）注入 —— 本层只接受已经解析好的
 * {@link Principal}，不解析任何身份字符串。
 */
public final class CairnTools {

    private final SemanticModel model;
    private final AccessPolicy policy;
    private final SqlDialect dialect;
    private final ConceptClosure closure;
    /**
     * 执行器。为 null 时 {@code query_metrics} 只编译不执行，
     * 并在结果里明说「未配置数据源」—— 不假装执行了。
     */
    private final com.liusongbo.cairn.exec.QueryRunner runner;

    /**
     * 查询前闸门（IAM 数据范围，阶段 4）。HTTP 入口注入；stdio 为 null。
     * 返回非 null 表示拒绝本次查询（fail-closed，不进入编译）。
     */
    public interface QueryGate {
        /** @return null=放行；非 null=错误结果（与工具正常返回同形），直接作为工具结果返回 */
        Map<String, Object> check(SemanticModel model, MetricQuery query, Principal who);
    }

    /** 审计记录接口（HTTP 入口注入；stdio 为 null = 不记）。 */
    public interface AuditHook {
        void record(String outcome, String reason, MetricQuery query, String sql,
                    List<Object> params, Integer rowCount, boolean truncated,
                    long elapsedMs, String error, Principal who);
    }

    /** 拒绝统计来源：天数 → 视图。null 表示未接审计库。 */
    private final java.util.function.IntFunction<com.liusongbo.cairn.web.audit.RejectionStatsView>
            rejectionStats;
    private final QueryGate queryGate;
    private final AuditHook auditHook;

    public SemanticModel model() {
        return model;
    }

    // ────────────────────────────────────────────────────────
    // list_metrics
    // ────────────────────────────────────────────────────────

    /**
     * 列出指标。
     *
     * @param who 谁在查 —— 决定哪些指标会被标成 forbidden
     */
    public List<Map<String, Object>> listMetrics(Principal who) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Toolbox.MetricSummary m : Toolbox.listMetrics(model, policy, who)) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", m.name());
            o.put("description", m.description());
            o.put("dataset", m.dataset());
            o.put("additive", m.additive());
            o.put("datatype", m.datatype());
            o.put("forbidden", m.forbidden());
            out.add(o);
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // describe_metric
    // ────────────────────────────────────────────────────────

    /**
     * 单个指标的说明，含安全维度与已知的坑。
     *
     * <p>这里把「不安全的维度」也带出来 —— 与 {@code get_dimensions} 不同。
     * 区别是用途：{@code get_dimensions} 是给 agent 选维度用的，只给安全的；
     * 而 {@code describe_metric} 是解释性工具，agent 已经拿着一个指标了，
     * 它需要知道「为什么某个维度不行」才好回答用户。
     */
    public Map<String, Object> describeMetric(String name, Principal who) {
        Toolbox.MetricDetail d = Toolbox.describeMetric(
                model, name, policy, who, closure, dialect);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", d.summary().name());
        out.put("description", d.summary().description());
        out.put("expression", d.expression());
        out.put("dataset", d.summary().dataset());
        out.put("additive", d.summary().additive());
        out.put("forbidden", d.summary().forbidden());
        out.put("safeDimensions", safeDims(d.safeDimensions()));
        out.put("unsafeDimensions", unsafeDims(d.unsafeDimensions()));
        return out;
    }

    // ────────────────────────────────────────────────────────
    // get_dimensions —— 只给安全维度
    // ────────────────────────────────────────────────────────

    /**
     * 某个指标能安全组合的维度名。
     *
     * <p>这是 Cairn 在 agent 场景下最关键的一个工具：把不确定性挡在
     * agent 决策之前。agent 根本看不到会出错的组合（设计文档 5.2）。
     */
    public List<String> getDimensions(String metric, Principal who) {
        return Toolbox.safeDimensionNames(model, metric, policy, who, closure, dialect);
    }

    /**
     * 安全维度 + 每个维度的元数据。
     *
     * <p>与 {@link #getDimensions} 的区别：那个只给名字，这个告诉你
     * **哪些是必须的、为什么必须**。
     *
     * <p>{@code required=true} 的维度含义是：**去掉它，这个指标就查不了**。
     * agent 拿到它之后不必先撞一次 {@code MISSING_WINDOW_GROUP_BY} 才知道。
     */
    public Toolbox.DimensionScan dimensionDetails(String metric, Principal who) {
        var m = model.metric(metric).orElseThrow(
                () -> new IllegalArgumentException("指标不存在：" + metric));
        return Toolbox.scanDimensions(model, m, policy, who, closure, dialect);
    }

    // ────────────────────────────────────────────────────────
    // query_metrics —— 编译并（若配了数据源）执行
    // ────────────────────────────────────────────────────────

    /**
     * 执行一次指标查询，返回结构化结果。
     *
     * <p>成功与拒绝都是**正常返回**，用 {@code status} 区分 ——
     * 不抛异常。原因见 {@link CompileResult} 的类注释：
     * 拒绝是这个项目的产品，不是故障。
     *
     * @param metrics  指标名
     * @param groupBy  维度名
     * @param filters  筛选。每个元素是一张 map（field/operator/value），可为 null
     * @param grain    day/month/year，可为 null
     * @param limit    行数上限，可为 null
     */
    public Map<String, Object> queryMetrics(List<String> metrics, List<String> groupBy,
                                            List<Map<String, Object>> filters, String grain,
                                            Integer limit, Principal who) {
        return queryMetrics(metrics, groupBy, filters, grain, null, null, limit, who);
    }

    /**
     * 执行一次指标查询（带时间范围与排序）。
     *
     * @param timeRange  {{field, from, to}}，可为 null
     * @param orderBy    [{field, direction}]，可为 null
     */
    public Map<String, Object> queryMetrics(List<String> metrics, List<String> groupBy,
                                            List<Map<String, Object>> filters, String grain,
                                            Map<String, Object> timeRange,
                                            List<Map<String, Object>> orderBy,
                                            Integer limit, Principal who) {
        MetricQuery query;
        try {
            query = new MetricQuery(
                    metrics,
                    groupBy,
                    parseFilters(filters),
                    parseGrain(grain),
                    parseTimeRange(timeRange),
                    parseOrderBy(orderBy),
                    limit);
        } catch (IllegalArgumentException e) {
            return error("bad_request", e.getMessage());
        }

        long start = System.nanoTime();
        if (queryGate != null) {
            Map<String, Object> denied;
            try {
                denied = queryGate.check(model, query, who);
            } catch (RuntimeException e) {
                denied = error("scope_unavailable", "数据范围校验失败，查询被拒绝");
            }
            if (denied != null) {
                audit("REJECTED", "SCOPE_DENIED", query, null, null, null, false,
                        elapsedMs(start), null, who);
                return denied;
            }
        }

        CompileResult result;
        try {
            result = com.liusongbo.cairn.spec.Cairn.compile(model, query, dialect, policy, who, closure);
        } catch (RuntimeException e) {
            audit("FAILED", null, query, null, null, null, false, elapsedMs(start),
                    "编译内部错误", who);
            // 编译期不该抛异常。抛了就是引擎 bug —— 不把堆栈泄给 agent，
            // 但要能追查，所以带上消息。
            return error("internal", "编译内部错误：" + e.getClass().getSimpleName());
        }

        if (result instanceof CompileResult.Rejected r) {
            audit("REJECTED", r.primaryReason().name(), query, null, null, null, false,
                    elapsedMs(start), null, who);
            return rejectedBody(r);
        }

        var compiled = (CompileResult.Compiled) result;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "compiled");
        out.put("sql", compiled.sql());
        out.put("params", compiled.params());
        out.put("plan", planBody(compiled));
        // 证据包：为什么这个数字可信（ADR-0031）。与 plan 分开给 ——
        // plan 说「读了什么」，evidence 说「凭什么对」。
        if (compiled.evidence() != null) {
            out.put("evidence", evidenceBody(compiled.evidence()));
        }

        if (runner == null) {
            // 没配数据源：明说只编译了。**不返回一个空的 rows 假装执行过** ——
            // 那会让 agent 以为「查询成功，但没数据」。
            audit("COMPILED", null, query, compiled.sql(), compiled.params(),
                    null, false, elapsedMs(start), null, who);
            out.put("executed", false);
            out.put("note", "未配置数据源，只生成 SQL 未执行。设置 CAIRN_JDBC_URL 后可执行。");
            return out;
        }

        try {
            var outcome = runner.run(model, compiled.executionPlan(),
                    compiled.sql(), compiled.params());
            audit("EXECUTED", null, query, compiled.sql(), compiled.params(),
                    outcome.rowCount(), outcome.truncated(), elapsedMs(start), null, who);
            out.put("status", "executed");
            out.put("executed", true);
            out.put("columns", outcome.columns());
            out.put("rows", outcome.rows());
            out.put("rowCount", outcome.rowCount());
            out.put("truncated", outcome.truncated());
            if (outcome.truncated()) {
                out.put("rowLimit", outcome.rowLimit());
            }
            out.put("elapsedMs", outcome.elapsedMs());
            return out;
        } catch (com.liusongbo.cairn.exec.DataSources.UnknownDatasourceException e) {
            audit("FAILED", null, query, compiled.sql(), compiled.params(), null, false,
                    elapsedMs(start), "数据源未配置", who);
            // 模型引用了未配置的数据源 —— 配置问题，不是 agent 的错
            return error("datasource_missing", e.getMessage());
        } catch (IllegalStateException e) {
            audit("REJECTED", "UNSUPPORTED", query, compiled.sql(), compiled.params(),
                    null, false, elapsedMs(start), e.getMessage(), who);
            // 跨库查询等不支持的情况
            return error("unsupported", e.getMessage());
        } catch (java.sql.SQLException e) {
            audit("FAILED", null, query, compiled.sql(), compiled.params(), null, false,
                    elapsedMs(start), "执行失败", who);
            // 不把驱动原始错误吐出去：可能含表名、列名、连接串片段
            return error("execution_failed", "查询执行失败（详见服务端日志）");
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private void audit(String outcome, String reason, MetricQuery query, String sql,
                       List<Object> params, Integer rowCount, boolean truncated,
                       long elapsedMs, String error, Principal who) {
        if (auditHook == null) {
            return;
        }
        try {
            auditHook.record(outcome, reason, query, sql, params, rowCount, truncated,
                    elapsedMs, error, who);
        } catch (RuntimeException ignored) {
            // 审计失败不影响工具结果（与 HTTP 侧 ADR-0009 同一约定）
        }
    }

    // ────────────────────────────────────────────────────────
    // lineage —— 指标从哪来；改了这个影响谁
    // ────────────────────────────────────────────────────────

    /**
     * 指标血缘（正向）：这个指标读了哪些表、哪些列。
     *
     * <p>用户问「这个数字怎么算出来的」「它读的是哪张表」，用它。
     */
    public Map<String, Object> lineage(String metricName) {
        Lineage.Trace t;
        try {
            t = Lineage.lineageOf(model, metricName);
        } catch (IllegalArgumentException e) {
            return error("unknown_metric", e.getMessage()
                    + "。可用的是：" + model.metrics().keySet());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("metric", t.metric());
        out.put("datasets", t.datasets());
        out.put("fields", t.fields());
        out.put("physicalTables", t.physical());
        return out;
    }

    /**
     * 字段影响面（反向）：改这个字段/这张表，会影响谁。
     *
     * <p>用户问「我要改 orders.amount，要回归哪些指标」，用它。
     *
     * <h2>为什么必须同时报 relationship</h2>
     *
     * <p>只用于 join 的字段（比如 orders.customer_id）不会出现在任何
     * 指标表达式里。如果只返回指标列表，用户会看到空的，以为血缘漏了。
     *
     * <p>所以一起返回「还用在哪些关系里」。
     */
    public Map<String, Object> fieldImpact(String fieldRef) {
        var lookup = model.lookupField(fieldRef);
        if (!(lookup instanceof com.liusongbo.cairn.spec.model.SemanticModel.FieldLookup.Found)) {
            return error("unknown_field",
                    "模型里没有字段「" + fieldRef + "」。请用 dataset.field 的写法。");
        }
        var r = Lineage.impactOfField(model, fieldRef);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("field", r.field());
        out.put("metrics", r.metrics());
        out.put("relationships", r.relationships());

        if (r.noImpact()) {
            out.put("note", "这个字段没有被任何指标或关系使用 —— 改它不会影响查询结果。");
        } else if (r.metrics().isEmpty()) {
            // 只影响关系，不影响指标值。这句话很重要：
            // 用户会以为「没影响」，实际上 join 会变。
            out.put("note", "这个字段不在任何指标表达式里，但它是 "
                    + String.join("、", r.relationships())
                    + " 的连接列 —— 改它会让 join 条件变，进而影响所有走这条关系的查询。");
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // join_paths —— 从 A 到 B 怎么走，会不会放大
    // ────────────────────────────────────────────────────────

    /**
     * 两个 dataset 之间的所有 join 路径，带安全性判定。
     *
     * <h2>agent 为什么需要它</h2>
     *
     * <p>「按区域汇总订单金额」这种问题，agent 知道两端的名字，
     * 但不知道中间该接哪张表、几条路径里哪条安全。它现在只能反复试
     * {@code query_metrics} 撞拒绝 —— 每次都是一次完整的编译。
     *
     * <p>给路径之后它一次就能选对。
     *
     * <h2>与 Dosi 的 concept_paths 的差异</h2>
     *
     * <p>那个只讲拓扑（经过哪些概念）；这里还回答**会不会放大行数** ——
     * 而后者才是 Cairn 关心的。
     *
     * @param from 起点 dataset
     * @param to   终点 dataset
     */
    public Map<String, Object> joinPaths(String from, String to) {
        Map<String, Object> out = new LinkedHashMap<>();

        // 先确认这两个名字在模型里 —— 说「没有路径」和「没有这张表」
        // 是两回事，混成一句会让 agent 以为图不够，实际上是名字打错了。
        if (model.dataset(from).isEmpty()) {
            return error("unknown_dataset",
                    "模型里没有 dataset「" + from + "」。可用的是：" + model.datasets().keySet());
        }
        if (model.dataset(to).isEmpty()) {
            return error("unknown_dataset",
                    "模型里没有 dataset「" + to + "」。可用的是：" + model.datasets().keySet());
        }

        List<Toolbox.JoinPath> paths;
        try {
            paths = Toolbox.joinPaths(model, from, to, 100);
        } catch (IllegalArgumentException e) {
            // 路径爆炸：明确说，而不是悄悄只给一部分
            return error("too_many_paths", e.getMessage());
        }

        out.put("from", from);
        out.put("to", to);
        out.put("pathCount", paths.size());

        if (paths.isEmpty()) {
            out.put("paths", List.of());
            out.put("note", "这两张表之间没有关联路径 —— 需要先在模型里声明 relationship。");
            return out;
        }

        boolean anySafe = paths.stream().anyMatch(Toolbox.JoinPath::provenSafe);
        out.put("hasSafePath", anySafe);
        if (!anySafe) {
            out.put("note", "**没有任何安全路径** —— 每一跳都会放大行数。"
                    + "跨这两张表聚合需要分开查。");
        }

        List<Map<String, Object>> list = new ArrayList<>();
        for (var p : paths) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("provenSafe", p.provenSafe());
            List<Map<String, Object>> steps = new ArrayList<>();
            for (var st : p.steps()) {
                Map<String, Object> so = new LinkedHashMap<>();
                so.put("from", st.from());
                so.put("to", st.to());
                so.put("relationship", st.relationship());
                so.put("cardinality", st.cardinality());
                so.put("expands", st.expands());
                steps.add(so);
            }
            o.put("steps", steps);
            if (!p.riskNotes().isEmpty()) {
                o.put("riskNotes", p.riskNotes());
            }
            list.add(o);
        }
        out.put("paths", list);
        return out;
    }

    // ────────────────────────────────────────────────────────
    // rejection_stats —— 拒绝统计：按原因聚合，指出该改什么
    // ────────────────────────────────────────────────────────

    /** 兼容构造：不带拒绝统计来源与钩子（返回 available=false）。 */
    public CairnTools(SemanticModel model, AccessPolicy policy, SqlDialect dialect,
                      ConceptClosure closure, com.liusongbo.cairn.exec.QueryRunner runner) {
        this(model, policy, dialect, closure, runner, null);
    }

    public CairnTools(SemanticModel model, AccessPolicy policy, SqlDialect dialect,
                      ConceptClosure closure, com.liusongbo.cairn.exec.QueryRunner runner,
                      java.util.function.IntFunction<com.liusongbo.cairn.web.audit.RejectionStatsView>
                              rejectionStats) {
        this(model, policy, dialect, closure, runner, rejectionStats, null, null);
    }

    public CairnTools(SemanticModel model, AccessPolicy policy, SqlDialect dialect,
                      ConceptClosure closure, com.liusongbo.cairn.exec.QueryRunner runner,
                      java.util.function.IntFunction<com.liusongbo.cairn.web.audit.RejectionStatsView>
                              rejectionStats,
                      QueryGate queryGate, AuditHook auditHook) {
        this.model = model;
        this.policy = policy;
        this.dialect = dialect;
        this.closure = closure == null ? ConceptClosure.none() : closure;
        this.runner = runner;
        this.rejectionStats = rejectionStats;
        this.queryGate = queryGate;
        this.auditHook = auditHook;
    }

    /**
     * 拒绝统计：最近 N 天被拒查询按原因聚合，带 fixableBy / 修复建议 / 受影响的 relationship。
     *
     * @param days 时间窗（天），默认 7，限制 1..365
     */
    public Map<String, Object> rejectionStats(Integer days) {
        int d = days == null ? 7 : Math.max(1, Math.min(days, 365));
        if (rejectionStats == null) {
            return com.liusongbo.cairn.web.audit.RejectionStatsView.unavailable(
                    "MCP 没有连接 Cairn 审计库，查不到拒绝统计。").toMap();
        }
        try {
            var view = rejectionStats.apply(d);
            if (view == null) {
                return com.liusongbo.cairn.web.audit.RejectionStatsView.unavailable(
                        "拒绝统计不可用。").toMap();
            }
            return view.toMap();
        } catch (RuntimeException e) {
            return error("internal", "拒绝统计失败：" + e.getMessage());
        }
    }

    // ────────────────────────────────────────────────────────
    // explain_rejection —— 解释上一次为什么拒绝
    // ────────────────────────────────────────────────────────

    /**
     * 重放一次查询并解释拒绝原因。
     *
     * <p>为什么需要它：agent 拿到 {@code status=rejected} 之后，
     * 光看 {@code reason} 枚举往往不知道下一步怎么办。
     * 这个工具把 {@link Toolbox.Explanation} 展开成
     * 「原因 + 建议 + 可直接重试的替代方案」。
     *
     * <p>参数与 {@code query_metrics} 相同 —— agent 可以把上一个失败的
     * 参数原样传进来。
     */
    public Map<String, Object> explainRejection(List<String> metrics, List<String> groupBy,
                                                List<Map<String, Object>> filters, String grain,
                                                Principal who) {
        return explainRejection(metrics, groupBy, filters, grain, null, null, who);
    }

    /** 重放并解释（带时间范围与排序，参数与 query_metrics 相同）。 */
    public Map<String, Object> explainRejection(List<String> metrics, List<String> groupBy,
                                                List<Map<String, Object>> filters, String grain,
                                                Map<String, Object> timeRange,
                                                List<Map<String, Object>> orderBy,
                                                Principal who) {
        MetricQuery query;
        try {
            query = new MetricQuery(metrics, groupBy, parseFilters(filters),
                    parseGrain(grain), parseTimeRange(timeRange), parseOrderBy(orderBy), null);
        } catch (IllegalArgumentException e) {
            return error("bad_request", e.getMessage());
        }

        CompileResult result;
        try {
            result = com.liusongbo.cairn.spec.Cairn.compile(model, query, dialect, policy, who, closure);
        } catch (RuntimeException e) {
            return error("internal", "编译内部错误：" + e.getClass().getSimpleName());
        }

        if (result instanceof CompileResult.Compiled) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.put("note", "这个查询能编译，没有被拒绝。");
            return out;
        }

        Toolbox.Explanation ex = Toolbox.explain((CompileResult.Rejected) result);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "rejected");
        out.put("reason", ex.reason());
        out.put("explain", ex.explain());
        out.put("suggestion", ex.suggestion());
        out.put("recoverable", ex.recoverable());
        // 谁能修 —— agent 靠它决定「继续试」还是「停下来叫人」。
        // 在 MODEL_AUTHOR / ADMIN 上重试是白费力气。
        out.put("fixableBy", ex.fixableBy());
        out.put("nextStep", nextStepFor(ex.fixableBy()));

        List<Map<String, Object>> diags = new ArrayList<>();
        for (Toolbox.DiagnosticView d : ex.diagnostics()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("reason", d.reason());
            o.put("severity", d.severity());
            o.put("message", d.message());
            o.put("related", d.related());
            diags.add(o);
        }
        out.put("diagnostics", diags);

        List<Map<String, Object>> alts = new ArrayList<>();
        for (Toolbox.AlternativeView a : ex.alternatives()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("description", a.description());
            o.put("metrics", a.metrics());
            o.put("groupBy", a.groupBy());
            alts.add(o);
        }
        out.put("alternatives", alts);
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 辅助
    // ────────────────────────────────────────────────────────

    private static List<Map<String, Object>> safeDims(List<Toolbox.DimensionOption> dims) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var d : dims) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", d.name());
            o.put("concept", d.concept());
            o.put("isTime", d.isTime());
            out.add(o);
        }
        return out;
    }

    private static List<Map<String, Object>> unsafeDims(List<Toolbox.UnsafeDimension> dims) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var d : dims) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", d.name());
            o.put("reason", d.reason().name());
            o.put("why", d.why());
            out.add(o);
        }
        return out;
    }

    /**
     * 证据包。**结构照搬，不加工** —— 它会被人拿去核对，
     * 这里换个说法就等于换了一个来源。
     */
    private static Map<String, Object> evidenceBody(
            com.liusongbo.cairn.spec.plan.Evidence e) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("allOk", e.allOk());

        Map<String, Object> path = new LinkedHashMap<>();
        path.put("metrics", e.path().metrics());
        path.put("factDatasets", e.path().factDatasets());
        List<Map<String, Object>> joins = new ArrayList<>();
        for (var j : e.path().joins()) {
            Map<String, Object> jm = new LinkedHashMap<>();
            jm.put("from", j.from());
            jm.put("to", j.to());
            jm.put("cardinality", j.cardinality());
            joins.add(jm);
        }
        path.put("joins", joins);
        o.put("path", path);

        List<Map<String, Object>> checks = new ArrayList<>();
        for (var c : e.checks()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("name", c.name());
            cm.put("ok", c.ok());
            cm.put("kind", c.kind().name());
            cm.put("detail", c.detail());
            checks.add(cm);
        }
        o.put("checks", checks);

        List<Map<String, Object>> scopes = new ArrayList<>();
        for (var sc : e.rowScopes()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("dataset", sc.dataset());
            sm.put("limited", sc.limited());
            if (sc.limited()) {
                sm.put("filters", sc.filters());
            }
            scopes.add(sm);
        }
        o.put("rowScopes", scopes);

        Map<String, Object> agg = new LinkedHashMap<>();
        agg.put("aggregateLocality", e.aggregation().aggregateLocality());
        agg.put("grain", e.aggregation().grain());
        agg.put("units", e.aggregation().units());
        o.put("aggregation", agg);

        // 层级展开读了哪张树 —— 不披露的话，agent 会以为只读了一张表。
        // 树的内容不完整时数字悄悄偏小，那是这个项目最防的失败模式。
        if (!e.hierarchies().isEmpty()) {
            List<Map<String, Object>> hs = new ArrayList<>();
            for (var h : e.hierarchies()) {
                Map<String, Object> hm = new LinkedHashMap<>();
                hm.put("concept", h.concept());
                hm.put("direction", h.direction());
                hm.put("seed", h.seed());
                hm.put("source", h.source());
                hm.put("viaClosure", h.viaClosure());
                hs.add(hm);
            }
            o.put("hierarchies", hs);
        }
        return o;
    }

    private static Map<String, Object> planBody(CompileResult.Compiled c) {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("aggregateLocality", c.plan().aggregateLocality());
        plan.put("grain", c.plan().grain());
        List<Map<String, Object>> orderBy = new ArrayList<>();
        for (var o : c.orderBy()) {
            Map<String, Object> ob = new LinkedHashMap<>();
            ob.put("field", o.field());
            ob.put("direction", o.direction().name());
            orderBy.add(ob);
        }
        plan.put("orderBy", orderBy);
        if (c.timeRange() != null) {
            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("field", c.timeRange().field());
            if (c.timeRange().from() != null) {
                tr.put("from", c.timeRange().from());
            }
            if (c.timeRange().to() != null) {
                tr.put("to", c.timeRange().to());
            }
            plan.put("timeRange", tr);
        }
        List<Map<String, Object>> joins = new ArrayList<>();
        for (var j : c.plan().joins()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("from", j.from());
            o.put("to", j.to());
            o.put("cardinality", j.cardinality());
            joins.add(o);
        }
        plan.put("joins", joins);
        List<String> notes = new ArrayList<>();
        for (var n : c.notes()) {
            notes.add(n.message());
        }
        plan.put("notes", notes);
        return plan;
    }

    private static Map<String, Object> rejectedBody(CompileResult.Rejected r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "rejected");
        out.put("reason", r.primaryReason().name());
        out.put("explain", r.primaryReason().explain());
        out.put("suggestion", r.primaryReason().suggestionTemplate());
        out.put("recoverable", r.primaryReason().isRecoverable());
        out.put("fixableBy", r.primaryReason().fixableBy().name());
        out.put("nextStep", nextStepFor(r.primaryReason().fixableBy().name()));

        List<Map<String, Object>> diags = new ArrayList<>();
        for (var d : r.diagnostics()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("reason", d.reason().name());
            o.put("severity", d.severity().name());
            o.put("message", d.message());
            o.put("related", d.related());
            diags.add(o);
        }
        out.put("diagnostics", diags);

        List<Map<String, Object>> alts = new ArrayList<>();
        for (var a : r.alternatives()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("description", a.description());
            o.put("metrics", a.metrics());
            o.put("groupBy", a.groupBy());
            alts.add(o);
        }
        out.put("alternatives", alts);
        return out;
    }

    /**
     * 把「谁能修」翻成一句 agent 能直接照做的话。
     *
     * <p>只给枚举名不够 —— agent 知道是 {@code MODEL_AUTHOR}，
     * 但不知道此刻该说什么。这句话是它可以直接转述给人的。
     */
    private static String nextStepFor(String fixableBy) {
        return switch (fixableBy) {
            case "AGENT" -> "这个可以自己改：按 suggestion / alternatives 调整查询后重试。";
            case "MODEL_AUTHOR" -> "这不是查询的问题，是模型配置缺失。"
                    + "重试不会有不同结果 —— 请告诉用户在模型里修，并说明改哪里。";
            case "ADMIN" -> "这是权限问题，重试不会有不同结果，也不应反复试探。"
                    + "请告诉用户需要申请权限。";
            default -> "";
        };
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "error");
        out.put("code", code);
        out.put("message", message);
        return out;
    }

    /**
     * 解析筛选参数。
     *
     * <p>每个元素形如 {@code {"field": "orders.region", "operator": "EQ", "value": "华东"}}。
     * 值按 JSON 类型映射：数字 → Number，布尔 → Bool，其余 → Text，null 且
     * 操作符是 IS_NULL → Null。
     *
     * <p><b>未知的操作符一律报错</b>，不猜。猜错的表现是
     * 「以为筛了 A，实际筛了 B」—— 用户拿到的是全量数据还以为筛过了。
     */
    static List<Filter> parseFilters(List<Map<String, Object>> filters) {
        if (filters == null || filters.isEmpty()) {
            return List.of();
        }
        List<Filter> out = new ArrayList<>();
        for (Map<String, Object> f : filters) {
            if (f == null) {
                throw new IllegalArgumentException("筛选条件不能为 null");
            }
            Object field = f.get("field");
            if (field == null || String.valueOf(field).isBlank()) {
                throw new IllegalArgumentException("筛选条件缺 field");
            }
            String opName = f.get("operator") == null ? "EQ" : String.valueOf(f.get("operator"));
            Filter.Operator op;
            try {
                op = Filter.Operator.valueOf(opName.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "未知的筛选操作符：" + opName + "。可用："
                                + java.util.Arrays.toString(Filter.Operator.values()));
            }

            Object raw = f.get("value");
            Filter.Value value;
            if (op == Filter.Operator.IS_NULL) {
                // 带了值就报错，不静默丢弃 —— 「传了但没生效」正是本项目在防的失败模式。
                // 客户端以为在按某个值筛，实际只判了个空。
                if (raw != null) {
                    throw new IllegalArgumentException(
                            "操作符 IS_NULL 不接受值（字段 " + field + "）");
                }
                value = new Filter.Value.Null();
            } else if (raw instanceof List<?> list) {
                List<Filter.Value> items = new ArrayList<>();
                for (Object item : list) {
                    items.add(scalar(item));
                }
                value = new Filter.Value.List(items);
            } else {
                value = scalar(raw);
            }
            if (op == Filter.Operator.IN_SUBTREE || op == Filter.Operator.IN_ANCESTORS) {
                // 层级筛选多要一句「哪棵概念树」。缺了就拒绝 —— 猜一个概念名
                // 会让它去展开另一棵树，而那返回的是**另一批实体的数据**。
                Object concept = f.get("hierarchyConcept");
                if (concept == null || String.valueOf(concept).isBlank()) {
                    throw new IllegalArgumentException(
                            "层级筛选（" + op + "）必须给 hierarchyConcept："
                                    + "要说清「这是哪个概念的树」，如 Dept（字段 " + field + "）");
                }
                if (value instanceof Filter.Value.List) {
                    throw new IllegalArgumentException(
                            "层级筛选的起点必须是一个具体值，不能是列表（字段 " + field + "）");
                }
                value = new Filter.Value.Hierarchy(String.valueOf(concept), value);
            } else if (f.get("hierarchyConcept") != null) {
                throw new IllegalArgumentException(
                        "hierarchyConcept 只用于 IN_SUBTREE / IN_ANCESTORS（字段 " + field + "）");
            }
            out.add(new Filter(String.valueOf(field), op, value));
        }
        return out;
    }

    private static Filter.Value scalar(Object raw) {
        if (raw == null) {
            throw new IllegalArgumentException("筛选值不能为 null；判断空请用 IS_NULL");
        }
        if (raw instanceof Number n) {
            return Filter.Value.number(n.doubleValue());
        }
        if (raw instanceof Boolean b) {
            return Filter.Value.bool(b);
        }
        return Filter.Value.text(String.valueOf(raw));
    }

    /**
     * 解析时间范围：{field, from, to}。未知键报错（与 HTTP 端点的 400 同一原则）。
     */
    static TimeRange parseTimeRange(Map<String, Object> tr) {
        if (tr == null) {
            return null;
        }
        for (String key : tr.keySet()) {
            if (!java.util.Set.of("field", "from", "to").contains(key)) {
                throw new IllegalArgumentException(
                        "timeRange 里有不认识的字段：" + key + "。允许 field / from / to");
            }
        }
        Object field = tr.get("field");
        Object from = tr.get("from");
        Object to = tr.get("to");
        return new TimeRange(
                field == null ? null : String.valueOf(field),
                from == null ? null : String.valueOf(from),
                to == null ? null : String.valueOf(to));
    }

    /**
     * 解析排序：[{field, direction}]。未知键报错。
     */
    static List<OrderBy> parseOrderBy(List<Map<String, Object>> orderBy) {
        if (orderBy == null || orderBy.isEmpty()) {
            return List.of();
        }
        List<OrderBy> out = new ArrayList<>();
        for (Map<String, Object> item : orderBy) {
            if (item == null) {
                throw new IllegalArgumentException("orderBy 的每一项不能为 null");
            }
            for (String key : item.keySet()) {
                if (!java.util.Set.of("field", "direction").contains(key)) {
                    throw new IllegalArgumentException(
                            "orderBy 里有不认识的字段：" + key + "。允许 field / direction");
                }
            }
            Object field = item.get("field");
            if (field == null || String.valueOf(field).isBlank()) {
                throw new IllegalArgumentException("orderBy 的每一项需要 field");
            }
            Object dir = item.get("direction");
            out.add(new OrderBy(String.valueOf(field),
                    OrderBy.parseDirection(dir == null ? null : String.valueOf(dir))));
        }
        return out;
    }

    /**
     * 解析粒度。复用 {@link TimeGrain#parse}，不另写一套映射 ——
     * 它的周/季度拒绝消息与 HTTP 端点保持一字不差。
     */
    private static TimeGrain parseGrain(String grain) {
        return TimeGrain.parse(grain);
    }
}
