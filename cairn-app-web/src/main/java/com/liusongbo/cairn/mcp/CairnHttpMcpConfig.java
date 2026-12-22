package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.service.CairnQueryService;
import com.liusongbo.cairn.web.service.ModelProvider;
import com.liusongbo.cairn.web.service.RejectionStatsService;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletSseServerTransportProvider;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * MCP 的 HTTP/SSE 传输（运维与工程接入）。
 *
 * <h2>两条传输</h2>
 *
 * <ul>
 *   <li><b>Streamable HTTP</b>（推荐，2025-03-26）：单端点 {@code /mcp}，
 *       POST/GET/DELETE 复用；不保持长连接，适合网关/负载均衡后的远程客户端。</li>
 *   <li><b>旧版 HTTP+SSE</b>（2024-11-05）：{@code GET /sse} 建流，
 *       {@code POST /mcp/message?sessionId=...} 发消息；给还不支持 Streamable HTTP 的客户端。</li>
 * </ul>
 *
 * <p>两者与 stdio 共享 9 个工具与同一份运行态（{@link McpHttpSupport}）。
 * 和 {@code cairn serve} 同端口 —— 不需要单独起进程，也不依赖 stdio 子进程。
 *
 * <h2>安全</h2>
 *
 * <p>身份由安全链负责：IAM 开启时 {@code /mcp}、{@code /sse}、{@code /mcp/message}
 * 都要求认证（未认证 401 JSON），工具用 IAM 主体执行；关闭时与 {@code /query} 一样
 * 信任 {@code X-Cairn-*} 头（部署在内网/反代之后）。CSRF 对这三个端点豁免
 * （客户端用 Bearer 或会话，不带页面 CSRF 头）。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cairn.mcp.enabled", havingValue = "true", matchIfMissing = true)
public class CairnHttpMcpConfig {

    private static final Logger log = LoggerFactory.getLogger(CairnHttpMcpConfig.class);

    public static final String STREAMABLE_ENDPOINT = "/mcp";
    public static final String SSE_ENDPOINT = "/sse";
    public static final String SSE_MESSAGE_ENDPOINT = "/mcp/message";

    @Bean
    public McpHttpSupport cairnMcpHttpSupport(CairnQueryService queryService,
                                              ModelProvider modelProvider,
                                              RejectionStatsService rejectionStats,
                                              AuditSink auditSink,
                                              @Value("${cairn.iam.enabled:false}") boolean iamEnabled) {
        return new McpHttpSupport(queryService, modelProvider, rejectionStats, auditSink, iamEnabled);
    }

    @Bean
    public ServletRegistrationBean<HttpServletStreamableServerTransportProvider>
            cairnMcpStreamableServlet(McpHttpSupport support, CairnProperties props) {
        var builder = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(CairnMcpJson.mapper())
                .mcpEndpoint(STREAMABLE_ENDPOINT)
                .contextExtractor(support.extractor());
        long keepAlive = props.mcp().keepAliveMs();
        if (keepAlive > 0) {
            builder.keepAliveInterval(Duration.ofMillis(keepAlive));
        }
        var servlet = builder.build();
        var reg = new ServletRegistrationBean<>(servlet, STREAMABLE_ENDPOINT);
        reg.setName("cairnMcpStreamable");
        reg.setLoadOnStartup(1);
        reg.setAsyncSupported(true);
        return reg;
    }

    @Bean(destroyMethod = "closeGracefully")
    public McpSyncServer cairnMcpStreamableServer(
            @Qualifier("cairnMcpStreamableServlet")
            ServletRegistrationBean<HttpServletStreamableServerTransportProvider> registration,
            McpHttpSupport support) {
        McpSyncServer server = new CairnMcpServer(support.toolsSupplier(), support.principalResolver())
                .start(registration.getServlet());
        log.info("MCP Streamable HTTP 已挂载：{}（身份：{}）", STREAMABLE_ENDPOINT,
                support.iamEnabled() ? "IAM 已认证主体" : "X-Cairn-* 头，无认证");
        return server;
    }

    @Bean
    @ConditionalOnProperty(name = "cairn.mcp.sse-enabled", havingValue = "true", matchIfMissing = true)
    public ServletRegistrationBean<HttpServletSseServerTransportProvider>
            cairnMcpSseServlet(McpHttpSupport support, CairnProperties props) {
        var builder = HttpServletSseServerTransportProvider.builder()
                .jsonMapper(CairnMcpJson.mapper())
                .baseUrl("")
                .sseEndpoint(SSE_ENDPOINT)
                .messageEndpoint(SSE_MESSAGE_ENDPOINT)
                .contextExtractor(support.extractor());
        long keepAlive = props.mcp().keepAliveMs();
        if (keepAlive > 0) {
            builder.keepAliveInterval(Duration.ofMillis(keepAlive));
        }
        var servlet = builder.build();
        var reg = new ServletRegistrationBean<>(servlet, SSE_ENDPOINT, SSE_MESSAGE_ENDPOINT);
        reg.setName("cairnMcpSse");
        reg.setLoadOnStartup(1);
        reg.setAsyncSupported(true);
        return reg;
    }

    @Bean(destroyMethod = "closeGracefully")
    @ConditionalOnProperty(name = "cairn.mcp.sse-enabled", havingValue = "true", matchIfMissing = true)
    public McpSyncServer cairnMcpSseServer(
            @Qualifier("cairnMcpSseServlet")
            ServletRegistrationBean<HttpServletSseServerTransportProvider> registration,
            McpHttpSupport support) {
        McpSyncServer server = new CairnMcpServer(support.toolsSupplier(), support.principalResolver())
                .start(registration.getServlet());
        log.info("MCP HTTP+SSE 已挂载：{} + {}（旧版 2024-11-05 客户端）",
                SSE_ENDPOINT, SSE_MESSAGE_ENDPOINT);
        return server;
    }
}
