package com.cairn.runtime;

import com.cairn.spec.Cairn;
import com.cairn.spec.auth.AccessPolicy;
import com.cairn.spec.auth.Policies;
import com.cairn.spec.auth.Principal;
import com.cairn.spec.emit.SqlDialect;
import com.cairn.spec.ir.Filter;
import com.cairn.spec.ir.MetricQuery;
import com.cairn.spec.ir.TimeGrain;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.plan.CompileResult;
import com.cairn.runtime.audit.AuditRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * HTTP 服务：把 {@link Cairn#compile} 暴露出去。
 *
 * <h2>为什么不用 Spring</h2>
 *
 * <p>JDK 自带 {@code com.sun.net.httpserver} 够用：两个端点、JSON 进出、无状态。
 * Spring 会带来 30MB+ 依赖与一套生命周期，而这个模块的全部价值是
 * 「把编译结果稳定地吐给调用方」。
 *
 * <p>需要 Spring 的接入方可以在自己的应用里直接调 {@link Cairn#compile} ——
 * 那才是本项目的核心，HTTP 只是众多外壳之一。
 *
 * <h2>两个端点</h2>
 *
 * <ul>
 *   <li>{@code POST /compile} —— 编译查询，返回 SQL 或拒绝原因</li>
 *   <li>{@code GET /health} —— 存活探针</li>
 * </ul>
 *
 * <h2>身份从哪里来</h2>
 *
 * <p>本服务**不做认证**。它信任调用方传来的身份头
 * （{@code X-Cairn-User}、{@code X-Cairn-Roles}、{@code X-Cairn-*}）。
 *
 * <p>这是刻意的：认证是网关的职责，语义层不该重新发明一套。
 * 但**部署时必须把它放在可信网关之后** —— 否则任何人都能伪造身份头。
 * 这一点写在 {@link #CairnServer} 的启动日志里。
 */
public final class CairnServer {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(CairnServer.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 模型来源。文件加载时是固定一个；Web 平台用 StoreBackedProvider（ADR-0010）。 */
    private final com.cairn.runtime.config.ModelProvider modelProvider;
    /**
     * 生效中的权限策略。
     *
     * <p><b>必须可变</b>，理由与 {@link #ontology} 相同：运维在配置台里
     * 改完策略，查询侧要立即用新的。之前这里是 final，改完策略得重启
     * 服务 —— 而运维会以为改生效了，于是「我刚配的权限没起作用」
     * 变成一次安全事故的成因。
     *
     * <p>用 volatile 而不是锁：读多写极少，策略对象本身不可变。
     */
    private volatile AccessPolicy policy;
    private final HttpServer server;
    /**
     * 执行器。**为 null 时 {@code /query} 返回 503** ——
     * 没配数据源的服务只能编译，不能执行。见 ADR-0008。
     */
    private final com.cairn.exec.QueryRunner runner;
    /** 审计。默认 noop —— 不配就是没有，不会因为「忘了配」而假装有。 */
    private final com.cairn.runtime.audit.AuditSink audit;
    /** 数据源池，服务停止时要关。可能为 null。 */
    private final AutoCloseable poolToClose;
    /** 本体。空本体表示不启用概念闭包展开（ADR-0013）。 */
    /**
     * 生效中的本体。
     *
     * <p>**必须可变**：配置台里发布一个新本体后，查询侧要立即用新的。
     * 之前这里是 final，发布后配置台自己刷新了，查询服务还拿着启动时那份 ——
     * 用户在界面上看到「已发布」，去查询发现按父概念筛没展开，
     * 以为本体功能坏了。重启才生效，而他不会想到要重启。
     *
     * <p>用 {@code volatile} 而不是锁：读多写极少，且本体对象本身不可变，
     * 换引用就够了。
     */
    private volatile com.cairn.ontology.Ontology ontology;

    /**
     * 请求没写 {@code dialect} 时用的方言。
     *
     * <p><b>不能写死 postgresql。</b> 服务连的是 MySQL 数据源、却按 PG 生成
     * 双引号标识符时，MySQL 会把它当字符串字面量或直接报语法错 ——
     * 查询全部失败，而错误信息里只看到一段带双引号的 SQL，
     * 看不出「方言选错了」。
     */
    private final SqlDialect defaultDialect;

    private CairnServer(com.cairn.runtime.config.ModelProvider modelProvider,
                        AccessPolicy policy, HttpServer server,
                        com.cairn.exec.QueryRunner runner,
                        com.cairn.runtime.audit.AuditSink audit,
                        AutoCloseable poolToClose) {
        this(modelProvider, policy, server, runner, audit, poolToClose,
                com.cairn.ontology.Ontology.empty(), SqlDialect.POSTGRESQL);
    }

    private CairnServer(com.cairn.runtime.config.ModelProvider modelProvider,
                        AccessPolicy policy, HttpServer server,
                        com.cairn.exec.QueryRunner runner,
                        com.cairn.runtime.audit.AuditSink audit,
                        AutoCloseable poolToClose,
                        com.cairn.ontology.Ontology ontology,
                        SqlDialect defaultDialect) {
        this.ontology = ontology == null
                ? com.cairn.ontology.Ontology.empty() : ontology;
        this.defaultDialect = defaultDialect == null
                ? SqlDialect.POSTGRESQL : defaultDialect;
        this.modelProvider = modelProvider;
        this.policy = policy == null ? Policies.denyAll() : policy;
        this.server = server;
        this.runner = runner;
        this.audit = audit;
        this.poolToClose = poolToClose;
    }

    /**
     * 起一个服务。
     *
     * @param port   端口。0 表示随机（测试用）
     * @param model  语义模型
     * @param policy 权限策略。**默认给 denyAll** —— 见 start 的重载
     */
    public static CairnServer start(int port, SemanticModel model, AccessPolicy policy)
            throws IOException {
        return start(port, model, policy, null);
    }

    /**
     * 起服务，带执行能力。
     *
     * @param runner 执行器。为 null 时 {@code /query} 返回 503 ——
     *               没配数据源的服务只能编译
     */
    public static CairnServer start(int port, SemanticModel model, AccessPolicy policy,
                                    com.cairn.exec.QueryRunner runner)
            throws IOException {
        return start(port, com.cairn.runtime.config.ModelProvider.of(model), policy, runner,
                com.cairn.runtime.audit.AuditSink.noop(), null);
    }

    /** 用固定模型起服务（文件加载场景）。 */
    public static CairnServer start(int port, SemanticModel model, AccessPolicy policy,
                                    com.cairn.exec.QueryRunner runner,
                                    com.cairn.runtime.audit.AuditSink audit,
                                    AutoCloseable poolToClose) throws IOException {
        return start(port, com.cairn.runtime.config.ModelProvider.of(model), policy, runner,
                audit, poolToClose);
    }

    /**
     * 起服务，带审计与可关闭的资源。
     *
     * @param audit       审计写入器。**为 null 时用 noop** ——
     *                    不配就是没有审计，不假装有
     * @param poolToClose 服务停止时要关的资源（连接池）。可为 null
     */
    public static CairnServer start(int port,
                                    com.cairn.runtime.config.ModelProvider modelProvider,
                                    AccessPolicy policy,
                                    com.cairn.exec.QueryRunner runner,
                                    com.cairn.runtime.audit.AuditSink audit,
                                    AutoCloseable poolToClose)
            throws IOException {
        return start(port, modelProvider, policy, runner, audit, poolToClose,
                com.cairn.ontology.Ontology.empty());
    }

    /** 带本体的启动。本体决定「按父概念筛选」是否自动展开成子概念（ADR-0013）。 */
    public static CairnServer start(int port,
                                    com.cairn.runtime.config.ModelProvider modelProvider,
                                    AccessPolicy policy,
                                    com.cairn.exec.QueryRunner runner,
                                    com.cairn.runtime.audit.AuditSink audit,
                                    AutoCloseable poolToClose,
                                    com.cairn.ontology.Ontology ontology)
            throws IOException {
        return start(port, modelProvider, policy, runner, audit, poolToClose,
                ontology, SqlDialect.POSTGRESQL);
    }

    /**
     * 带本体与默认方言的启动。
     *
     * @param defaultDialect 请求没写 {@code dialect} 时用的方言。
     *                       应当与数据源实际连的库一致 —— 见字段注释
     */
    public static CairnServer start(int port,
                                    com.cairn.runtime.config.ModelProvider modelProvider,
                                    AccessPolicy policy,
                                    com.cairn.exec.QueryRunner runner,
                                    com.cairn.runtime.audit.AuditSink audit,
                                    AutoCloseable poolToClose,
                                    com.cairn.ontology.Ontology ontology,
                                    SqlDialect defaultDialect)
            throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress(port), 0);
        CairnServer s = new CairnServer(modelProvider, policy, http, runner,
                audit == null ? com.cairn.runtime.audit.AuditSink.noop() : audit,
                poolToClose, ontology, defaultDialect);

        http.createContext("/health", s::handleHealth);
        http.createContext("/compile", s::handleCompile);
        http.createContext("/query", s::handleQuery);
        http.createContext("/models", s::handleModels);
        http.setExecutor(Executors.newFixedThreadPool(4));
        http.start();

        log.info("监听 :{}", s.port());
        // 安全提示用 WARN 而不是 INFO —— 它们说的是风险，
        // 被默认级别藏起来就等于没说（ADR-0012）
        log.warn("本服务不做认证，信任 X-Cairn-* 身份头。"
                + "部署时必须放在可信网关之后，否则身份可被伪造。");
        if (policy == Policies.open() || isOpenLike(policy)) {
            log.warn("当前策略可能是全放行，仅适用于本地开发。");
        }
        return s;
    }

    /** 便捷：全拒策略。没配策略时的安全默认。 */
    public static CairnServer start(int port, SemanticModel model) throws IOException {
        return start(port, model, Policies.denyAll());
    }

    private static boolean isOpenLike(AccessPolicy p) {
        // 粗略判断：对匿名主体放行 revenue 之类无从判断，这里只对比 identity
        return p == Policies.open();
    }

    /**
     * 换掉生效中的本体。配置台发布本体后调用。
     *
     * @param o 新本体。null 视为空本体
     * @return 换之前的本体（可用于回滚）
     */
    public com.cairn.ontology.Ontology swapOntology(com.cairn.ontology.Ontology o) {
        var prev = this.ontology;
        this.ontology = o == null ? com.cairn.ontology.Ontology.empty() : o;
        log.info("查询侧本体已更新：{}（{} 个概念）",
                this.ontology.name(), this.ontology.concepts().size());
        return prev;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /**
     * 换掉生效中的权限策略。配置台保存策略后调用。
     *
     * <p>与 {@link #swapOntology} 同一个理由：不换的话，运维改完策略
     * 得重启才生效 —— 而他不会知道要重启，于是「配了但没起作用」
     * 变成一次安全事故的成因。
     *
     * @param p 新策略。**null 视为全拒** —— 不是「保持不变」。
     *          传 null 通常意味着调用方拿不到策略，那必须落到最安全的一边
     * @return 换之前的策略
     */
    public AccessPolicy swapPolicy(AccessPolicy p) {
        var prev = this.policy;
        this.policy = p == null ? Policies.denyAll() : p;
        String desc = this.policy instanceof com.cairn.spec.auth.RuleBasedPolicy r
                ? r.rules().size() + " 条规则"
                : this.policy.getClass().getSimpleName();
        log.info("查询侧权限策略已更新：{}", desc);
        return prev;
    }

    public void stop() {
        server.stop(0);
        // 关连接池。**必须关** —— 不关的话那些连接会一直挂在数据库上，
        // 直到被服务端超时踢掉。重启几次之后数据库的连接数就翻倍了。
        if (poolToClose != null) {
            try {
                poolToClose.close();
            } catch (Exception e) {
                log.warn("关闭连接池失败：{}", e.getMessage());
            }
        }
    }

    // ────────────────────────────────────────────────────────
    // 端点
    // ────────────────────────────────────────────────────────

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            respond(ex, 405, error("method", "只支持 GET"));
            return;
        }
        respond(ex, 200, Map.of("status", "ok"));
    }

    private void handleCompile(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) {
            respond(ex, 405, error("method", "只支持 POST"));
            return;
        }

        JsonNode body;
        try (InputStream in = ex.getRequestBody()) {
            body = JSON.readTree(in);
        } catch (IOException e) {
            respond(ex, 400, error("bad_json", "请求体不是合法 JSON"));
            return;
        }

        MetricQuery query;
        SqlDialect dialect;
        try {
            query = parseQuery(body);
            dialect = SqlDialect.of(textOr(body, "dialect", defaultDialectOf()));
        } catch (IllegalArgumentException e) {
            respond(ex, 400, error("bad_request", e.getMessage()));
            return;
        }

        Principal who = principalFrom(ex);
        String traceId = newTraceId();
        long start = System.nanoTime();

        SemanticModel model;
        try {
            model = requireModel(textOr(body, "model", "default"));
        } catch (NoPublishedModelException e) {
            respond(ex, 409, error("model_not_published", e.getMessage()));
            return;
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
            respond(ex, 500, error("internal", "编译内部错误"));
            return;
        }

        if (result instanceof CompileResult.Compiled c) {
            auditRecord(traceId, who, AuditRecord.Outcome.COMPILED, query,
                    c.sql(), c.params(), null, null, false, elapsedMs(start), null);
            respond(ex, 200, compiledBody(c));
        } else {
            var r = (CompileResult.Rejected) result;
            // 拒绝不是 5xx —— 它是正常结果。用 422 与「请求格式错」区分开。
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    null, null, r.primaryReason().name(), null, false,
                    elapsedMs(start), null);
            respond(ex, 422, rejectedBody(r));
        }
    }

    /**
     * 编译并执行。
     *
     * <p><b>只接受 MetricQuery，不接受任意 SQL。</b>见 ADR-0008 ——
     * 留一个 SQL 旁路会让基数判定与行级权限同时失效。
     */
    private void handleQuery(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) {
            respond(ex, 405, error("method", "只支持 POST"));
            return;
        }
        if (runner == null) {
            respond(ex, 503, error("no_datasource",
                    "本服务未配置数据源，只能编译不能执行。请用 /compile。"));
            return;
        }

        JsonNode body;
        try (InputStream in = ex.getRequestBody()) {
            body = JSON.readTree(in);
        } catch (IOException e) {
            respond(ex, 400, error("bad_json", "请求体不是合法 JSON"));
            return;
        }

        MetricQuery query;
        SqlDialect dialect;
        try {
            query = parseQuery(body);
            dialect = SqlDialect.of(textOr(body, "dialect",
                    defaultDialectOf()));
        } catch (IllegalArgumentException e) {
            respond(ex, 400, error("bad_request", e.getMessage()));
            return;
        }

        Principal who = principalFrom(ex);
        String traceId = newTraceId();
        long start = System.nanoTime();

        SemanticModel model;
        try {
            model = requireModel(textOr(body, "model", "default"));
        } catch (NoPublishedModelException e) {
            respond(ex, 409, error("model_not_published", e.getMessage()));
            return;
        }

        CompileResult result;
        try {
            result = Cairn.compile(model, query, dialect, policy, who, ontology);
        } catch (RuntimeException e) {
            log.error("编译内部错误 principal={}", who.userId(), e);
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query, null, null,
                    null, null, false, elapsedMs(start), "编译内部错误");
            respond(ex, 500, error("internal", "编译内部错误"));
            return;
        }

        if (result instanceof CompileResult.Rejected r) {
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    null, null, r.primaryReason().name(), null, false,
                    elapsedMs(start), null);
            respond(ex, 422, rejectedBody(r));
            return;
        }

        var compiled = (CompileResult.Compiled) result;
        try {
            var outcome = runner.run(model, compiled.executionPlan(),
                    compiled.sql(), compiled.params());
            auditRecord(traceId, who, AuditRecord.Outcome.EXECUTED, query,
                    compiled.sql(), compiled.params(), null,
                    outcome.rowCount(), outcome.truncated(),
                    elapsedMs(start), null);
            respond(ex, 200, queryBody(compiled, outcome));
        } catch (com.cairn.exec.DataSources.UnknownDatasourceException e) {
            // 模型引用了未配置的数据源 —— 是配置问题，不是调用方的错
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query,
                    compiled.sql(), compiled.params(), null, null, false,
                    elapsedMs(start), "数据源未配置");
            respond(ex, 500, error("datasource_missing", e.getMessage()));
        } catch (IllegalStateException e) {
            // 跨库查询等不支持的情况
            auditRecord(traceId, who, AuditRecord.Outcome.REJECTED, query,
                    compiled.sql(), compiled.params(), "UNSUPPORTED", null, false,
                    elapsedMs(start), e.getMessage());
            respond(ex, 400, error("unsupported", e.getMessage()));
        } catch (java.sql.SQLException e) {
            // 执行失败。**不把驱动原始错误直接吐出去** ——
            // 它可能含表名、列名、甚至连接串片段。
            // 不打参数值 —— 可能含敏感信息（ADR-0012）
            log.error("执行失败 principal={}：{}", who.userId(), e.getMessage());
            auditRecord(traceId, who, AuditRecord.Outcome.FAILED, query,
                    compiled.sql(), compiled.params(), null, null, false,
                    elapsedMs(start), "执行失败");
            respond(ex, 500, error("execution_failed", "查询执行失败"));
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
    private static final class NoPublishedModelException extends RuntimeException {
        NoPublishedModelException(String message) {
            super(message);
        }
    }

    /**
     * 列出可用的模型。
     *
     * <p>不列出版本细节 —— 那是配置管理端点的事。这里只告诉调用方
     * 「你能查哪些模型」，用于 /query 的 model 参数。
     */
    private void handleModels(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            respond(ex, 405, error("method", "只支持 GET"));
            return;
        }
        // 只在 provider 支持枚举时列出（文件加载场景只有一个）
        if (!(modelProvider instanceof com.cairn.runtime.config.StoreBackedProvider)) {
            ObjectNode out = JSON.createObjectNode();
            out.put("dynamic", false);
            out.put("note", "当前以文件模式运行，只有一个模型");
            respond(ex, 200, out);
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("dynamic", true);
        ArrayNode arr = out.putArray("models");
        // 需要 store 才能列 —— 由 ModelAdminServer 提供完整列表，
        // 这里只报告「是动态模式」，避免重复实现
        respond(ex, 200, out);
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
                             com.cairn.spec.ir.MetricQuery query, String sql,
                             java.util.List<Object> params, String reason,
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

    /** 服务端配置的唯一数据源方言；多数据源时用请求指定。 */
    private String defaultDialectOf() {
        return defaultDialect.name();
    }

    private ObjectNode queryBody(CompileResult.Compiled c,
                                 com.cairn.exec.QueryRunner.QueryOutcome o) {
        ObjectNode out = compiledBody(c);
        out.put("status", "executed");
        out.put("elapsedMs", o.elapsedMs());
        ArrayNode cols = out.putArray("columns");
        o.columns().forEach(cols::add);
        ArrayNode rows = out.putArray("rows");
        for (var row : o.rows()) {
            ArrayNode r = rows.addArray();
            for (Object v : row) {
                if (v == null) {
                    r.addNull();
                } else if (v instanceof java.math.BigDecimal bd) {
                    r.add(bd);
                } else if (v instanceof Number n) {
                    r.add(n.doubleValue());
                } else if (v instanceof Boolean b) {
                    r.add(b);
                } else {
                    r.add(String.valueOf(v));
                }
            }
        }
        // 截断必须显式告知（ADR-0008）
        out.put("truncated", o.truncated());
        if (o.truncated()) {
            out.put("rowLimit", o.rowLimit());
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 序列化
    // ────────────────────────────────────────────────────────

    private ObjectNode compiledBody(CompileResult.Compiled c) {
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "compiled");
        out.put("sql", c.sql());
        // 参数必须带出来：筛选值是参数化的（防注入），
        // 调用方拿到 WHERE x = ? 却不知道 ? 是什么就没法执行。
        ArrayNode params = out.putArray("params");
        for (Object p : c.params()) {
            if (p == null) {
                params.addNull();
            } else if (p instanceof Number n) {
                params.add(n.doubleValue());
            } else if (p instanceof Boolean b) {
                params.add(b);
            } else {
                params.add(String.valueOf(p));
            }
        }
        ObjectNode plan = out.putObject("plan");
        plan.put("aggregateLocality", c.plan().aggregateLocality());
        plan.put("grain", c.plan().grain());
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
    private ObjectNode evidenceBody(com.cairn.spec.plan.Evidence e) {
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

    private static ObjectNode error(String code, String message) {
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "error");
        out.put("code", code);
        out.put("message", message);
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 解析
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
            "model", "metrics", "groupBy", "filters", "grain", "limit", "dialect");

    private static void rejectUnknownKeys(JsonNode body, Set<String> allowed, String where) {
        List<String> unknown = new ArrayList<>();
        body.fieldNames().forEachRemaining(k -> {
            if (!allowed.contains(k)) {
                unknown.add(k);
            }
        });
        if (!unknown.isEmpty()) {
            java.util.Collections.sort(unknown);
            throw new IllegalArgumentException(
                    where + "里有不认识的字段：" + unknown + "。允许的字段：" + allowed.stream().sorted().toList());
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
        Integer limit = body.hasNonNull("limit") ? body.get("limit").asInt() : null;
        return new MetricQuery(metrics, groupBy, filters, grain, limit);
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
                        "层级筛选用 " + operator + " 时必须给 hierarchyConcept（要展开哪个概念的树）："
                                + field);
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

    /**
     * 从请求头取身份。
     *
     * <p><b>不做认证</b> —— 信任上游网关注入的头。见类注释。
     */
    private static Principal principalFrom(HttpExchange ex) {
        String user = header(ex, "X-Cairn-User");
        if (user == null || user.isBlank()) {
            return Principal.anonymous();
        }
        Set<String> roles = new java.util.LinkedHashSet<>();
        String roleHeader = header(ex, "X-Cairn-Roles");
        if (roleHeader != null) {
            for (String r : roleHeader.split(",")) {
                if (!r.isBlank()) {
                    roles.add(r.trim());
                }
            }
        }
        Map<String, String> attrs = new java.util.LinkedHashMap<>();
        for (var h : ex.getRequestHeaders().entrySet()) {
            // JDK 的 Headers 会把头名规范化成 Xxx-Xxx 形式，而不同实现
            // 对大小写的处理不一致。比较时统一转小写 —— 否则
            // X-Cairn-Attr-Region 匹配不上前缀，属性静默丢失，
            // 而丢属性的后果是「没有过滤条件」，也就是全放行。
            String k = h.getKey();
            if (k != null && k.toLowerCase(java.util.Locale.ROOT)
                    .startsWith("x-cairn-attr-")) {
                // HTTP 头只能是 ASCII（RFC 7230）。属性值里常有中文
                // （region=华东），所以约定用 URL 编码传。
                // 解码失败时保留原值 —— 那说明调用方直接传了 ASCII，
                // 不该因为我们多解一次就丢掉它。
                String raw = h.getValue().get(0);
                attrs.put(k.substring("X-Cairn-Attr-".length())
                                .toLowerCase(java.util.Locale.ROOT),
                        urlDecode(raw));
            }
        }
        return new Principal(user, roles, attrs);
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    private static String header(HttpExchange ex, String name) {
        List<String> v = ex.getRequestHeaders().get(name);
        if (v != null && !v.isEmpty()) {
            return v.get(0);
        }
        // 兜底：大小写不敏感地找一遍
        for (var e : ex.getRequestHeaders().entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                List<String> vals = e.getValue();
                return vals == null || vals.isEmpty() ? null : vals.get(0);
            }
        }
        return null;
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

    private static void respond(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
