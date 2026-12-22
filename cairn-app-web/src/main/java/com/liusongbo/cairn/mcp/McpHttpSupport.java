package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.audit.AuditRecord;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.audit.RejectionStatsView;
import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.web.service.CairnQueryService;
import com.liusongbo.cairn.web.service.ModelProvider;
import com.liusongbo.cairn.web.service.RejectionStatsService;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * HTTP/SSE 传输下的 MCP 运行时：把一次工具调用接到与 HTTP 端点相同的
 * 语义层运行态（当前发布的模型、策略、本体、可热替换的数据源、审计与数据范围闸门）。
 *
 * <h2>每次调用取当前快照</h2>
 *
 * <p>配置台发布模型/策略/本体、数据源注册表热更新之后，MCP 的下一次调用
 * 必须看到新配置，不能持有启动时的一份 {@code CairnTools}。
 *
 * <h2>身份只从传输层来</h2>
 *
 * <p>IAM 开启时取 Spring Security 已认证主体（Bearer 内省或会话）；
 * 关闭时沿用旧的 {@code X-Cairn-*} 头。工具参数里没有任何身份字段。
 * 未认证在 IAM 模式下由安全链在进入 servlet 之前就 401（fail-closed）。
 */
public final class McpHttpSupport {

    private static final Logger log = LoggerFactory.getLogger(McpHttpSupport.class);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final CairnQueryService queryService;
    private final ModelProvider modelProvider;
    private final RejectionStatsService rejectionStats;
    private final AuditSink auditSink;
    private final boolean iamEnabled;

    public McpHttpSupport(CairnQueryService queryService,
                          ModelProvider modelProvider,
                          RejectionStatsService rejectionStats,
                          AuditSink auditSink,
                          boolean iamEnabled) {
        this.queryService = queryService;
        this.modelProvider = modelProvider;
        this.rejectionStats = rejectionStats;
        this.auditSink = auditSink == null ? AuditSink.noop() : auditSink;
        this.iamEnabled = iamEnabled;
    }

    public boolean iamEnabled() {
        return iamEnabled;
    }

    /** 当前快照的工具集。没有已发布模型时抛 IllegalStateException（工具层转成 isError 结果）。 */
    public CairnTools tools() {
        SemanticModel model = modelProvider.current("default").orElseThrow(() ->
                new IllegalStateException(
                        "模型「default」没有已发布的版本，无法查询。请先在配置平台发布一个版本。"));
        AccessPolicy policy = queryService.policy();
        IntFunction<RejectionStatsView> stats = days -> rejectionStats.stats(days);
        CairnTools.QueryGate gate = (m, q, who) -> {
            ObjectNode denied = queryService.checkGate(m, q, who);
            if (denied == null) {
                return null;
            }
            return JSON.convertValue(denied, new TypeReference<Map<String, Object>>() {
            });
        };
        var runner = queryService.runner();
        return new CairnTools(model, policy, queryService.defaultDialect(),
                queryService.ontology(), runner == null || runner.isEmpty() ? null : runner,
                stats, gate, auditHook());
    }

    public Supplier<CairnTools> toolsSupplier() {
        return this::tools;
    }

    public CairnMcpServer.PrincipalResolver principalResolver() {
        return ctx -> {
            Object direct = ctx == null ? null : ctx.get(CairnMcpServer.PRINCIPAL_KEY);
            return direct instanceof Principal p ? p : Principal.anonymous();
        };
    }

    /**
     * 从每个 HTTP 请求提取 Cairn 主体，放进 {@link McpTransportContext}。
     * 在请求线程上同步执行（此时 Spring Security 上下文仍在），工具线程不再依赖 ThreadLocal。
     */
    public McpTransportContextExtractor<HttpServletRequest> extractor() {
        return request -> {
            Principal p;
            try {
                p = iamEnabled
                        ? CairnIamSupport.currentPrincipal()
                        : CairnIamSupport.fromCairnHeaders(request);
            } catch (RuntimeException e) {
                // 解析失败按匿名处理（策略对匿名默认拒绝，不会退化成放行）
                log.warn("MCP 请求身份解析失败，按匿名处理：{}", e.getClass().getSimpleName());
                p = Principal.anonymous();
            }
            if (p == null) {
                p = Principal.anonymous();
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put(CairnMcpServer.PRINCIPAL_KEY, p);
            return McpTransportContext.create(metadata);
        };
    }

    /** 把工具调用结果写进 Cairn 审计表（与 /query 同一张表、同一形状）。 */
    private CairnTools.AuditHook auditHook() {
        return (outcome, reason, query, sql, params, rowCount, truncated, elapsedMs, error, who) -> {
            Principal p = who == null ? Principal.anonymous() : who;
            try {
                auditSink.record(new AuditRecord(
                        UUID.randomUUID().toString().replace("-", ""),
                        Instant.now(),
                        p.userId(),
                        p.roles(),
                        AuditRecord.Outcome.valueOf(outcome),
                        reason,
                        query == null ? null : AuditRecord.QueryIntent.of(query),
                        sql,
                        params == null ? List.of() : new ArrayList<>(params),
                        rowCount,
                        truncated,
                        elapsedMs,
                        error));
            } catch (RuntimeException e) {
                // AuditSink 约定不抛；这里再兜一次，绝不让审计拖垮工具结果
                log.error("MCP 审计记录失败：{}", e.getClass().getSimpleName());
            }
        };
    }
}
