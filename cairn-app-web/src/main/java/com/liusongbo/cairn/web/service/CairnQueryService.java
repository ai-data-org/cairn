package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.audit.AuditRecord;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.OrderBy;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.ir.TimeRange;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.liusongbo.cairn.web.http.Result;

/**
 * 查询语义层的核心服务：编译与执行。
 *
 * <h2>为什么从 HTTP 层抽出来</h2>
 *
 * <p>编译与执行是**业务**，HTTP 只是外壳。业务逻辑与 HTTP 解耦后，
 * 换一个外壳（Spring MVC、gRPC、MCP）不必复制业务代码。
 *
 * <p>现在这里只有业务：**接收一个已经解析好的请求，返回一个结果对象**。
 * 序列化成 JSON 由控制器负责，取身份由控制器负责。
 *
 * <h2>身份与策略</h2>
 *
 * <p>策略与本体都是**可变**的：配置台改完要立即生效。用 volatile 而不是锁，
 * 因为读多写极少，且两个对象本身不可变。
 */
public class CairnQueryService {

    private static final Logger log = LoggerFactory.getLogger(CairnQueryService.class);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final com.liusongbo.cairn.web.service.ModelProvider modelProvider;
    /** 有效策略：{@link #basePolicy} 经 {@link #policyDecorator} 包装后的结果。 */
    private volatile AccessPolicy policy;
    /** 配置台存入/启动加载的原始策略，不含 IAM 数据范围包装。 */
    private volatile AccessPolicy basePolicy;
    /** 策略包装器（IAM DATA 维度桥接）。默认 null，IAM 关闭时始终为 null。 */
    private volatile java.util.function.UnaryOperator<AccessPolicy> policyDecorator;
    private volatile com.liusongbo.cairn.ontology.Ontology ontology;
    private final com.liusongbo.cairn.exec.QueryRunner runner;
    private final AuditSink audit;
    /** 默认方言。数据源热更新后方言可能变化（单一方言时跟随注册表），所以不是 final。 */
    private volatile SqlDialect defaultDialect;
    /**
     * 查询前的数据范围闸门（IAM DATA 维度桥接，阶段 4）。默认无闸门；
     * 返回 null 表示允许编译/执行，返回非 null 表示拒绝（fail-closed）。
     */
    private volatile com.liusongbo.cairn.web.security.QueryGate queryGate;

    public CairnQueryService(com.liusongbo.cairn.web.service.ModelProvider modelProvider,
                             AccessPolicy policy,
                             com.liusongbo.cairn.ontology.Ontology ontology,
                             com.liusongbo.cairn.exec.QueryRunner runner,
                             AuditSink audit,
                             SqlDialect defaultDialect) {
        this.modelProvider = modelProvider;
        AccessPolicy initial = policy == null ? com.liusongbo.cairn.spec.auth.Policies.denyAll() : policy;
        this.basePolicy = initial;
        this.policy = initial;
        this.ontology = ontology == null ? com.liusongbo.cairn.ontology.Ontology.empty() : ontology;
        this.runner = runner;
        this.audit = audit == null ? AuditSink.noop() : audit;
        this.defaultDialect = defaultDialect == null ? SqlDialect.POSTGRESQL : defaultDialect;
    }

    /** 换策略。配置台保存后由 {@code PolicyHotReload} 调。 */
    public void swapPolicy(AccessPolicy p) {
        AccessPolicy next = p == null ? com.liusongbo.cairn.spec.auth.Policies.denyAll() : p;
        this.basePolicy = next;
        var decorator = policyDecorator;
        this.policy = decorator == null ? next : decorator.apply(next);
    }

    /**
     * 安装/替换策略包装器（IAM DATA 维度桥接）。
     *
     * <p>包装器在每次 {@link #swapPolicy} 之后重新应用，所以配置台保存策略
     * 不会把 IAM 数据范围覆盖掉。
     */
    public void setPolicyDecorator(java.util.function.UnaryOperator<AccessPolicy> decorator) {
        this.policyDecorator = decorator;
        AccessPolicy base = this.basePolicy;
        this.policy = decorator == null ? base : decorator.apply(base);
    }

    /** 换本体。配置台发布后由 {@code OntologyHotReload} 调。 */
    public void swapOntology(com.liusongbo.cairn.ontology.Ontology o) {
        this.ontology = o == null ? com.liusongbo.cairn.ontology.Ontology.empty() : o;
    }

    public AccessPolicy policy() {
        return policy;
    }

    /** 当前生效的本体（概念闭包）。配置台发布后会被热替换。 */
    public com.liusongbo.cairn.ontology.Ontology ontology() {
        return ontology;
    }

    /** 当前执行器（可能为空数据源，也可能被数据源注册表热替换）。供 MCP HTTP 等外壳复用。 */
    public com.liusongbo.cairn.exec.QueryRunner runner() {
        return runner;
    }

    /**
     * 查询前闸门（IAM 数据范围）。供其它外壳（MCP HTTP）复用同一判定：
     * 返回 null 表示放行，否则返回错误体（与 /compile、/query 的 403 体同形）。
     */
    public ObjectNode checkGate(SemanticModel model, MetricQuery query, Principal who) {
        return gateReject(model, query, who);
    }

    /** 设置/清除查询前闸门（IAM 数据范围桥接）。{@code null} = 不检查。 */
    public void setQueryGate(com.liusongbo.cairn.web.security.QueryGate gate) {
        this.queryGate = gate;
    }

    public com.liusongbo.cairn.web.security.QueryGate queryGate() {
        return queryGate;
    }

    /**
     * 跑一次闸门。通过返回 null；拒绝返回错误体（附带原因）。
     */
    private ObjectNode gateReject(SemanticModel model, MetricQuery query, Principal who) {
        var gate = queryGate;
        if (gate == null) {
            return null;
        }
        try {
            return gate.check(model, query, who);
        } catch (RuntimeException e) {
            log.error("数据范围闸门异常 principal={}", who.userId(), e);
            return error("scope_unavailable", "数据范围校验失败，查询被拒绝");
        }
    }

    public SqlDialect defaultDialect() {
        return defaultDialect;
    }

    /** 数据源热更新后切换默认方言。 */
    public void swapDefaultDialect(SqlDialect dialect) {
        if (dialect != null) {
            this.defaultDialect = dialect;
        }
    }

    /**
     * 一次编译或执行的结果。
     *
     * <p>用 record 而不是直接返回 JSON：控制器要能按结果类型决定状态码，
     * 而这个判断不该散落在 HTTP 层（「拒绝是 422 不是 500」是一条业务规则）。
     *
     * @param httpStatus 建议的 HTTP 状态码
     * @param body       响应体（已是 JSON 树）
     */
    public record Result(int httpStatus, ObjectNode body) {
    }

    // ────────────────────────────────────────────────────────
    // 编译
    // ────────────────────────────────────────────────────────

    /** 编译，不执行。 */
    public Result compile(JsonNode body, Principal who) {
        MetricQuery query;
        SqlDialect dialect;
        try {
            query = parseQuery(body);
            dialect = SqlDialect.of(textOr(body, "dialect", defaultDialect.name()));
        } catch (IllegalArgumentException e) {
            return new Result(400, error("bad_request", e.getMessage()));
        }

        String traceId = newTraceId();
        long start = System.nanoTime();

        SemanticModel model;
        try {
            model = requireModel(textOr(body, "model", "default"));
        } catch (NoPublishedModelException e) {
            return new Result(409, error("model_not_published", e.getMessage()));
        }

        ObjectNode gateDenied = gateReject(model, query, who);
        if (gateDenied != null) {
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    null, null, "SCOPE_DENIED", null, false, elapsedMs(start), null);
            return new Result(403, gateDenied);
        }

        CompileResult result;
        try {
            result = Cairn.compile(model, query, dialect, policy, who, ontology);
        } catch (RuntimeException e) {
            // 编译期不该抛异常（拒绝是返回值）。抛了就是引擎 bug ——
            // 记下来，但对调用方只说「内部错误」，不暴露堆栈。
            log.error("编译内部错误 principal={}", who.userId(), e);
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query, null, null,
                    null, null, false, elapsedMs(start), "编译内部错误");
            return new Result(500, error("internal", "编译内部错误"));
        }

        if (result instanceof CompileResult.Compiled c) {
            auditRecord(traceId, who, AuditRecord.Outcome.COMPILED, query,
                    c.sql(), c.params(), null, null, false, elapsedMs(start), null);
            return new Result(200, compiledBody(c));
        }
        var r = (CompileResult.Rejected) result;
        // 拒绝不是 5xx —— 它是正常结果。用 422 与「请求格式错」区分开。
        auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                null, null, r.primaryReason().name(), null, false,
                elapsedMs(start), null);
        return new Result(422, rejectedBody(r));
    }

    /**
     * 编译并执行。
     *
     * <p><b>只接受 MetricQuery，不接受任意 SQL。</b>见 ADR-0008 ——
     * 留一个 SQL 旁路会让基数判定与行级权限同时失效。
     */
    public Result query(JsonNode body, Principal who) {
        if (runner == null || runner.isEmpty()) {
            return new Result(503, error("no_datasource",
                    "本服务未配置数据源，只能编译不能执行。请用 /compile。"));
        }

        MetricQuery query;
        SqlDialect dialect;
        try {
            query = parseQuery(body);
            dialect = SqlDialect.of(textOr(body, "dialect", defaultDialect.name()));
        } catch (IllegalArgumentException e) {
            return new Result(400, error("bad_request", e.getMessage()));
        }

        String traceId = newTraceId();
        long start = System.nanoTime();

        SemanticModel model;
        try {
            model = requireModel(textOr(body, "model", "default"));
        } catch (NoPublishedModelException e) {
            return new Result(409, error("model_not_published", e.getMessage()));
        }

        ObjectNode gateDenied = gateReject(model, query, who);
        if (gateDenied != null) {
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    null, null, "SCOPE_DENIED", null, false, elapsedMs(start), null);
            return new Result(403, gateDenied);
        }

        CompileResult result;
        try {
            result = Cairn.compile(model, query, dialect, policy, who, ontology);
        } catch (RuntimeException e) {
            log.error("编译内部错误 principal={}", who.userId(), e);
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query, null, null,
                    null, null, false, elapsedMs(start), "编译内部错误");
            return new Result(500, error("internal", "编译内部错误"));
        }

        if (result instanceof CompileResult.Rejected r) {
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    null, null, r.primaryReason().name(), null, false,
                    elapsedMs(start), null);
            return new Result(422, rejectedBody(r));
        }

        var compiled = (CompileResult.Compiled) result;
        try {
            var outcome = runner.run(model, compiled.executionPlan(),
                    compiled.sql(), compiled.params());
            auditRecord(traceId, who, AuditRecord.Outcome.EXECUTED, query,
                    compiled.sql(), compiled.params(), null,
                    outcome.rowCount(), outcome.truncated(),
                    elapsedMs(start), null);
            return new Result(200, queryBody(compiled, outcome));
        } catch (com.liusongbo.cairn.exec.DataSources.UnknownDatasourceException e) {
            // 模型引用了未配置的数据源 —— 是配置问题，不是调用方的错
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query,
                    compiled.sql(), compiled.params(), null, null, false,
                    elapsedMs(start), "数据源未配置");
            return new Result(500, error("datasource_missing", e.getMessage()));
        } catch (IllegalStateException e) {
            // 跨库查询等不支持的情况
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    compiled.sql(), compiled.params(), "UNSUPPORTED", null, false,
                    elapsedMs(start), e.getMessage());
            return new Result(400, error("unsupported", e.getMessage()));
        } catch (java.sql.SQLException e) {
            // 执行失败。**不把驱动原始错误直接吐出去** ——
            // 它可能含表名、列名、甚至连接串片段。
            // 不打参数值 —— 可能含敏感信息（ADR-0012）
            log.error("执行失败 principal={}：{}", who.userId(), e.getMessage());
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query,
                    compiled.sql(), compiled.params(), null, null, false,
                    elapsedMs(start), "执行失败");
            return new Result(500, error("execution_failed", "查询执行失败"));
        }
    }

    /**
     * 取模型。没有已发布版本时抛 —— **不回落到草稿**（ADR-0010）。
     *
     * <p>响应 409 而不是 404：404 会让调用方以为「模型名写错了」。
     * 而这里的情况通常是「模型建了但还没发布」。
     */
    private SemanticModel requireModel(String modelName) {
        return modelProvider.current(modelName).orElseThrow(() ->
                new NoPublishedModelException(
                        "模型「" + modelName + "」没有已发布的版本，无法查询。"
                                + "请先在配置平台发布一个版本。"));
    }

    /** 没有已发布版本。**不是错误** —— 刚建的模型就是这个状态。 */
    static final class NoPublishedModelException extends RuntimeException {
        NoPublishedModelException(String message) {
            super(message);
        }
    }

    /** 当前可查询的模型名（已发布）。 */
    public java.util.List<String> availableModels() {
        return modelProvider.publishedModelNames();
    }

    // ────────────────────────────────────────────────────────
    // 审计
    // ────────────────────────────────────────────────────────

    private static String newTraceId() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /**
     * 记一条审计。**不抛异常** —— 见 ADR-0009：
     * 审计写失败不该让一次正常的查询返回 500。
     */
    private void auditRecord(String traceId, Principal who, AuditRecord.Outcome outcome,
                             MetricQuery query, String sql,
                             List<Object> params, String reason,
                             Integer rowCount, boolean truncated, long elapsedMs,
                             String error) {
        try {
            audit.record(new AuditRecord(
                    traceId, java.time.Instant.now(), who.userId(), who.roles(),
                    outcome, reason,
                    query == null ? null : AuditRecord.QueryIntent.of(query),
                    sql, params, rowCount, truncated, elapsedMs, error));
        } catch (RuntimeException e) {
            // 连构造记录都失败了 —— 这是 bug，不是审计库的问题
            log.error("构造审计记录失败 trace={}", traceId, e);
        }
    }

    // ────────────────────────────────────────────────────────
    // 响应体构造
    // ────────────────────────────────────────────────────────

    private ObjectNode queryBody(CompileResult.Compiled c,
                                 com.liusongbo.cairn.exec.QueryRunner.QueryOutcome o) {
        ObjectNode out = compiledBody(c);
        out.put("status", "executed");
        out.put("elapsedMs", o.elapsedMs());
        ArrayNode cols = out.putArray("columns");
        o.columns().forEach(cols::add);
        ArrayNode rows = out.putArray("rows");
        for (var row : o.rows()) {
            ArrayNode r = rows.addArray();
            for (Object v : row) {
                addValue(r, v);
            }
        }
        // 截断必须显式告知（ADR-0008）
        out.put("truncated", o.truncated());
        if (o.truncated()) {
            out.put("rowLimit", o.rowLimit());
        }
        return out;
    }

    private static void addValue(ArrayNode arr, Object v) {
        if (v == null) {
            arr.addNull();
        } else if (v instanceof java.math.BigDecimal bd) {
            arr.add(bd);
        } else if (v instanceof Number n) {
            arr.add(n.doubleValue());
        } else if (v instanceof Boolean b) {
            arr.add(b);
        } else {
            arr.add(String.valueOf(v));
        }
    }

    private ObjectNode compiledBody(CompileResult.Compiled c) {
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "compiled");
        out.put("sql", c.sql());
        // 参数必须带出来：筛选值是参数化的（防注入），
        // 调用方拿到 WHERE x = ? 却不知道 ? 是什么就没法执行。
        ArrayNode params = out.putArray("params");
        for (Object p : c.params()) {
            addValue(params, p);
        }
        ObjectNode plan = out.putObject("plan");
        plan.put("aggregateLocality", c.plan().aggregateLocality());
        plan.put("grain", c.plan().grain());
        ArrayNode orderBy = plan.putArray("orderBy");
        for (var o : c.orderBy()) {
            ObjectNode ob = orderBy.addObject();
            ob.put("field", o.field());
            ob.put("direction", o.direction().name());
        }
        if (c.timeRange() != null) {
            ObjectNode tr = plan.putObject("timeRange");
            tr.put("field", c.timeRange().field());
            if (c.timeRange().from() != null) {
                tr.put("from", c.timeRange().from());
            }
            if (c.timeRange().to() != null) {
                tr.put("to", c.timeRange().to());
            }
        }
        ArrayNode joins = plan.putArray("joins");
        for (var j : c.plan().joins()) {
            ObjectNode o = joins.addObject();
            o.put("from", j.from());
            o.put("to", j.to());
            o.put("cardinality", j.cardinality());
        }
        if (c.evidence() != null) {
            out.set("evidence", evidenceBody(c.evidence()));
        }
        ArrayNode notes = out.putArray("notes");
        for (var n : c.notes()) {
            notes.add(n.message());
        }
        return out;
    }

    /**
     * 证据包：为什么这个数字可信（ADR-0031）。
     *
     * <p>结构照搬编译产物，不加工 —— 它会被拿去核对。
     * 这里换个说法就等于换了一个来源。
     */
    private ObjectNode evidenceBody(com.liusongbo.cairn.spec.plan.Evidence e) {
        ObjectNode o = JSON.createObjectNode();
        o.put("allOk", e.allOk());

        ObjectNode path = o.putObject("path");
        ArrayNode ms = path.putArray("metrics");
        e.path().metrics().forEach(ms::add);
        ArrayNode facts = path.putArray("factDatasets");
        e.path().factDatasets().forEach(facts::add);
        ArrayNode joins = path.putArray("joins");
        for (var j : e.path().joins()) {
            ObjectNode jm = joins.addObject();
            jm.put("from", j.from());
            jm.put("to", j.to());
            jm.put("cardinality", j.cardinality());
        }

        ArrayNode checks = o.putArray("checks");
        for (var c : e.checks()) {
            ObjectNode cm = checks.addObject();
            cm.put("name", c.name());
            cm.put("ok", c.ok());
            cm.put("kind", c.kind().name());
            cm.put("detail", c.detail());
        }

        ArrayNode scopes = o.putArray("rowScopes");
        for (var sc : e.rowScopes()) {
            ObjectNode sm = scopes.addObject();
            sm.put("dataset", sc.dataset());
            sm.put("limited", sc.limited());
            if (sc.limited()) {
                ArrayNode fl = sm.putArray("filters");
                sc.filters().forEach(fl::add);
            }
        }

        ObjectNode agg = o.putObject("aggregation");
        agg.put("aggregateLocality", e.aggregation().aggregateLocality());
        agg.put("grain", e.aggregation().grain());
        agg.put("units", e.aggregation().units());

        // 层级展开读了哪张树。与 join 一样属于「读了什么」，必须披露。
        if (!e.hierarchies().isEmpty()) {
            ArrayNode hs = o.putArray("hierarchies");
            for (var h : e.hierarchies()) {
                ObjectNode hm = hs.addObject();
                hm.put("concept", h.concept());
                hm.put("direction", h.direction());
                hm.put("seed", h.seed());
                hm.put("source", h.source());
                hm.put("viaClosure", h.viaClosure());
            }
        }
        return o;
    }

    private ObjectNode rejectedBody(CompileResult.Rejected r) {
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "rejected");
        out.put("reason", r.primaryReason().name());
        // 「谁来修」与「修得好吗」—— 与 MCP 的 explain_rejection 同口径。
        // 客户端靠它决定是让用户改查询、叫模型作者，还是找管理员。
        // 少了这两个字段，UI 只能把三种完全不同的拒绝涂成同一个红色。
        out.put("fixableBy", r.primaryReason().fixableBy().name());
        out.put("recoverable", r.primaryReason().isRecoverable());
        out.put("explain", r.primaryReason().explain());
        ArrayNode diags = out.putArray("diagnostics");
        for (var d : r.diagnostics()) {
            ObjectNode o = diags.addObject();
            o.put("reason", d.reason().name());
            o.put("severity", d.severity().name());
            o.put("message", d.message());
            ArrayNode rel = o.putArray("related");
            d.related().forEach(rel::add);
        }
        // 替代方案：让 agent 能自我修复
        ArrayNode alts = out.putArray("alternatives");
        for (var a : r.alternatives()) {
            ObjectNode o = alts.addObject();
            o.put("description", a.description());
            ArrayNode ms = o.putArray("metrics");
            a.metrics().forEach(ms::add);
            ArrayNode gb = o.putArray("groupBy");
            a.groupBy().forEach(gb::add);
        }
        return out;
    }

    static ObjectNode error(String code, String message) {
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "error");
        out.put("code", code);
        out.put("message", message);
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 请求解析
    // ────────────────────────────────────────────────────────

    /**
     * 请求体里允许出现的顶层键。**别的键一律报错。**
     *
     * <p>之前多传的键被静默丢弃。实测踩过：给筛选条件写成
     * {@code {"field": "orders.region", "operator": "EQ", "value": "x", "concept": "Dept"}}，
     * 心想「按概念筛」。{@code concept} 被丢了，于是 SQL 里是
     * {@code WHERE region = 'x'} —— 条件照常生效，只是**没有**做闭包展开，
     * 用户拿到的是全量数据，还以为筛过了。
     *
     * <p>这个项目的立身之本是「宁可报错，不出可疑的数」，所以：
     * 拼错的键、想当然的键，都必须变成 400。
     */
    private static final Set<String> QUERY_KEYS = Set.of(
            "model", "metrics", "groupBy", "filters", "grain", "timeRange", "orderBy",
            "limit", "dialect");

    private static void rejectUnknownKeys(JsonNode body, Set<String> allowed, String where) {
        List<String> unknown = new ArrayList<>();
        body.propertyNames().forEach(k -> {
            if (!allowed.contains(k)) {
                unknown.add(k);
            }
        });
        if (!unknown.isEmpty()) {
            java.util.Collections.sort(unknown);
            throw new IllegalArgumentException(
                    where + "里有不认识的字段：" + unknown + "。允许的字段："
                            + allowed.stream().sorted().toList());
        }
    }

    private static MetricQuery parseQuery(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("请求体必须是 JSON 对象");
        }
        rejectUnknownKeys(body, QUERY_KEYS, "请求体");
        List<String> metrics = strings(body.get("metrics"));
        if (metrics.isEmpty()) {
            throw new IllegalArgumentException("metrics 不能为空");
        }
        List<String> groupBy = strings(body.get("groupBy"));
        List<Filter> filters = new ArrayList<>();
        JsonNode f = body.get("filters");
        if (f != null && f.isArray()) {
            for (JsonNode n : f) {
                filters.add(parseFilter(n));
            }
        }
        TimeGrain grain = TimeGrain.parse(textOr(body, "grain", "day"));
        TimeRange timeRange = body.hasNonNull("timeRange") ? parseTimeRange(body.get("timeRange")) : null;
        List<OrderBy> orderBy = body.hasNonNull("orderBy") ? parseOrderBy(body.get("orderBy")) : List.of();
        Integer limit = body.hasNonNull("limit") ? body.get("limit").asInt() : null;
        return new MetricQuery(metrics, groupBy, filters, grain, timeRange, orderBy, limit);
    }

    private static final Set<String> TIME_RANGE_KEYS = Set.of("field", "from", "to");

    private static TimeRange parseTimeRange(JsonNode n) {
        if (n == null || !n.isObject()) {
            throw new IllegalArgumentException("timeRange 必须是 JSON 对象 {field, from, to}");
        }
        rejectUnknownKeys(n, TIME_RANGE_KEYS, "timeRange");
        String field = textOr(n, "field", null);
        return new TimeRange(field, textOr(n, "from", null), textOr(n, "to", null));
    }

    private static final Set<String> ORDER_BY_KEYS = Set.of("field", "direction");

    private static List<OrderBy> parseOrderBy(JsonNode n) {
        if (n == null || !n.isArray()) {
            throw new IllegalArgumentException("orderBy 必须是数组");
        }
        List<OrderBy> out = new ArrayList<>();
        for (JsonNode item : n) {
            if (item.isTextual()) {
                // 简写： "revenue" 或 "revenue desc"
                String[] parts = item.asText().trim().split("\\s+");
                if (parts.length == 0 || parts[0].isEmpty() || parts.length > 2) {
                    throw new IllegalArgumentException("不认识的 orderBy 写法：" + item.asText());
                }
                out.add(new OrderBy(parts[0],
                        parts.length == 2 ? OrderBy.parseDirection(parts[1]) : OrderBy.Direction.ASC));
            } else if (item.isObject()) {
                rejectUnknownKeys(item, ORDER_BY_KEYS, "orderBy 项");
                String field = textOr(item, "field", null);
                out.add(new OrderBy(field, OrderBy.parseDirection(textOr(item, "direction", "asc"))));
            } else {
                throw new IllegalArgumentException("orderBy 的每一项必须是字符串或 {field, direction} 对象");
            }
        }
        return out;
    }

    /**
     * 筛选条件允许的键。
     *
     * <p>概念闭包是靠 {@code value} 写成概念名触发的，不是靠 {@code concept} 键 ——
     * 所以这里没有 {@code concept}。而层级筛选**需要**多一个键：起点值之外
     * 还得说清「这是哪个概念的树」，那句话没有地方放。
     */
    private static final Set<String> FILTER_KEYS =
            Set.of("field", "operator", "value", "hierarchyConcept");

    private static Filter parseFilter(JsonNode n) {
        if (n == null || !n.isObject()) {
            throw new IllegalArgumentException("筛选条件必须是 JSON 对象");
        }
        rejectUnknownKeys(n, FILTER_KEYS, "筛选条件");
        String field = textOr(n, "field", null);
        String op = textOr(n, "operator", "EQ");
        Filter.Operator operator;
        try {
            operator = Filter.Operator.valueOf(op.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不认识的 operator：" + op);
        }
        if (operator == Filter.Operator.IS_NULL) {
            return new Filter(field, operator, new Filter.Value.Null());
        }
        JsonNode v = n.get("value");
        if (v == null) {
            throw new IllegalArgumentException("筛选条件缺 value：" + field);
        }
        if (operator == Filter.Operator.IN_SUBTREE || operator == Filter.Operator.IN_ANCESTORS) {
            // value 是**起点**，概念名单独给。两者都要，缺一个就拒绝 ——
            // 缺概念名的话没人知道该展开哪棵树。
            String concept = textOr(n, "hierarchyConcept", null);
            if (concept == null || concept.isBlank()) {
                throw new IllegalArgumentException(
                        "层级筛选用 " + operator + " 时必须给 hierarchyConcept"
                                + "（要展开哪个概念的树）：" + field);
            }
            return new Filter(field, operator,
                    new Filter.Value.Hierarchy(concept, valueOf(v)));
        }
        if (n.hasNonNull("hierarchyConcept")) {
            throw new IllegalArgumentException(
                    "hierarchyConcept 只在 IN_SUBTREE / IN_ANCESTORS 上有意义：" + field);
        }
        return new Filter(field, operator, valueOf(v));
    }

    private static Filter.Value valueOf(JsonNode v) {
        if (v.isNumber()) {
            return Filter.Value.number(v.asDouble());
        }
        if (v.isBoolean()) {
            return Filter.Value.bool(v.asBoolean());
        }
        if (v.isArray()) {
            List<Filter.Value> items = new ArrayList<>();
            for (JsonNode item : v) {
                items.add(valueOf(item));
            }
            return new Filter.Value.List(items);
        }
        return Filter.Value.text(v.asText());
    }

    private static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n != null && n.isArray()) {
            for (JsonNode x : n) {
                if (x.isTextual()) {
                    out.add(x.asText());
                }
            }
        }
        return out;
    }

    private static String textOr(JsonNode n, String key, String fallback) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || v.isNull() ? fallback : v.asText();
    }

    /** 供控制器与测试用：把 JSON 文本解析成树。 */
    public static JsonNode readTree(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(bytes);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("请求体不是合法 JSON");
        }
    }
}
