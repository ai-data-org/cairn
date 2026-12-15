package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.web.service.AdminContext;
import com.liusongbo.cairn.web.spring.AdminSpringConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.sql.Connection;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 配置台 Spring 应用的启动与生命周期。
 *
 * <p>原来这里是 4000 行的 {@code ModelAdminServer}（手工分派 + 手拼 JSON）。
 * 现在所有端点都是真正的 {@code @RestController}，业务在 {@code service} 层，
 * 共享状态在 {@link AdminContext}。这个类只保留原来外部调用方（{@code Main}、
 * 测试）用到的入口：启动、端口、停止，以及几个运行时注入 setter。
 */
public final class AdminServer {

    private static final Logger log = LoggerFactory.getLogger(AdminServer.class);

    private final AdminContext context;
    private ConfigurableApplicationContext spring;

    private AdminServer(AdminContext context) {
        this.context = context;
    }

    public static AdminServer start(int port, ModelStore store) throws Exception {
        return start(port, store, null, "postgresql");
    }

    /**
     * @param auditConn      审计库连接。为 null 时影响面显示「不可用」
     * @param defaultDialect 影响面回放用的方言
     */
    public static AdminServer start(int port, ModelStore store,
                                    Connection auditConn, String defaultDialect)
            throws Exception {
        AdminContext ctx = new AdminContext(store, auditConn, defaultDialect);
        AdminServer server = new AdminServer(ctx);
        server.spring = new SpringApplicationBuilder(AdminSpringConfig.class)
                .web(WebApplicationType.SERVLET)
                .properties(
                        "server.port=" + port,
                        "spring.main.banner-mode=off")
                .initializers(c -> c.getBeanFactory()
                        .registerSingleton("cairnAdminContext", ctx))
                .run();
        log.info("配置管理端点监听 :{}", server.port());
        log.warn("配置管理端点不做认证。必须部署在内网或反向代理认证之后。");
        return server;
    }

    public int port() {
        return ((WebServerApplicationContext) spring).getWebServer().getPort();
    }

    public void stop() {
        if (spring != null) {
            spring.close();
        }
    }

    // ── 运行时状态注入（委托给 AdminContext）──

    void setTableCheckConnection(Callable<Connection> supplier) {
        context.setTableCheckConnection(supplier);
    }

    public void setBusinessConnections(Function<String, Connection> open,
                                       Function<String, String> dialect) {
        context.setBusinessConnections(open, dialect);
    }

    public void setActiveOntology(Ontology o) {
        context.setActiveOntology(o);
    }

    public void setActiveOntology(Ontology o, boolean published) {
        context.setActiveOntology(o, published);
    }

    public boolean conceptCheckEnabled() {
        return context.conceptCheckEnabled();
    }

    public void onOntologyChanged(Consumer<Ontology> listener) {
        context.onOntologyChanged(listener);
    }

    public void setQueryBase(String base) {
        context.setQueryBase(base);
    }

    public void onPolicyChanged(Consumer<AccessPolicy> listener) {
        context.onPolicyChanged(listener);
    }

    public AccessPolicy loadPolicy() {
        return context.loadPolicy();
    }

    public AccessPolicy activePolicy() {
        return context.activePolicy();
    }

    public void setPolicyEnforced(boolean enforced) {
        context.setPolicyEnforced(enforced);
    }

    public boolean policyEnforced() {
        return context.policyEnforced();
    }
}
