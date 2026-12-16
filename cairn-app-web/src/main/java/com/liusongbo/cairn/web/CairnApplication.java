package com.liusongbo.cairn.web;

import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.config.ModelProvider;
import com.liusongbo.cairn.web.config.ModelStore;
import com.liusongbo.cairn.web.config.AdminSpringConfig;
import com.liusongbo.cairn.web.config.CairnSpringConfig;
import com.liusongbo.cairn.web.config.AuditReadConnection;
import com.liusongbo.cairn.web.service.CairnQueryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.sql.Connection;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * Cairn 的唯一 Spring 应用（阶段 4：单一应用、单一 Spring MVC、单一端口）。
 *
 * <p>查询端点（{@code /compile}、{@code /query}、{@code /health}、{@code /models}）
 * 与配置台（{@code /api/v1/**}、{@code /console/**}）都在**同一个 Spring 上下文**里。
 * 文件模式（{@code cairn serve model.yaml}）没有配置库，不装配配置台的控制器与服务；
 * 配置库模式（{@code cairn serve --store}）同一上下文里两者都装配。
 *
 * <p>启动通过 {@link #start(Config)} 完成：调用方（{@code Main}、测试）把模型来源、
 * 策略、数据源、配置库等运行时依赖放进 {@link Config}，以单例 bean 注册进同一个
 * Spring 上下文。返回的 {@link Running} 是本次应用的句柄（端口、停止、热更新）。
 */
@Configuration(proxyBeanMethods = false)
@Import(CairnSpringConfig.class)
public class CairnApplication {

    private static final Logger log = LoggerFactory.getLogger(CairnApplication.class);

    /**
     * 只有带配置库（{@code store != null}）的部署才装配配置台。
     * 文件模式不加载配置台控制器/服务，避免要求一个不存在的配置库 bean。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "cairn.admin.enabled", havingValue = "true")
    @Import(AdminSpringConfig.class)
    static class AdminEnabled {
    }

    /**
     * 启动 Cairn 唯一应用。
     */
    public static Running start(Config cfg) {
        ConfigurableApplicationContext spring = new SpringApplicationBuilder(CairnApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties(
                        "server.port=" + cfg.port,
                        "spring.main.banner-mode=off",
                        "cairn.default-dialect=" + cfg.queryDialect.name(),
                        "cairn.admin-dialect=" + cfg.adminDialect,
                        "cairn.admin.enabled=" + (cfg.store != null),
                        "cairn.concept-check-enabled=" + cfg.conceptCheckEnabled,
                        "cairn.policy-enforced=" + cfg.policyEnforced)
                .initializers(c -> {
                    // 显式启动参数（端口、方言、开关）优先级最高：
                    // application.yml 与外部配置里即使写了同名项，也以调用方传入为准。
                    var startup = new java.util.LinkedHashMap<String, Object>();
                    startup.put("server.port", cfg.port);
                    startup.put("cairn.default-dialect", cfg.queryDialect.name());
                    startup.put("cairn.admin-dialect", cfg.adminDialect);
                    startup.put("cairn.admin.enabled", cfg.store != null);
                    startup.put("cairn.concept-check-enabled", cfg.conceptCheckEnabled);
                    startup.put("cairn.policy-enforced", cfg.policyEnforced);
                    c.getEnvironment().getPropertySources().addFirst(
                            new org.springframework.core.env.MapPropertySource(
                                    "cairnStartupProperties", startup));
                    var bf = c.getBeanFactory();
                    if (cfg.store != null) {
                        bf.registerSingleton("cairnModelStore", cfg.store);
                        bf.registerSingleton("cairnAuditReadConnection",
                                new AuditReadConnection(cfg.auditConn));
                    }
                    bf.registerSingleton("cairnModelProvider", cfg.modelProvider);
                    bf.registerSingleton("cairnPolicy",
                            cfg.policy == null ? Policies.denyAll() : cfg.policy);
                    bf.registerSingleton("cairnOntology",
                            cfg.ontology == null ? Ontology.empty() : cfg.ontology);
                    bf.registerSingleton("cairnAudit",
                            cfg.audit == null ? AuditSink.noop() : cfg.audit);
                    if (cfg.runner != null) {
                        bf.registerSingleton("cairnQueryRunner", cfg.runner);
                    }
                })
                .run();

        Running running = new Running(spring, cfg, cfg.poolToClose);
        if (cfg.store != null && cfg.businessOpen != null) {
            spring.getBean(com.liusongbo.cairn.web.service.BusinessDataSource.class)
                    .setBusinessConnections(cfg.businessOpen, cfg.businessDialect);
        }

        log.info("Cairn 监听 :{}（查询 /compile /query /health 与配置台 /api/v1/** /console/**）",
                running.port());
        log.warn("本服务不做认证，配置台亦无登录。必须部署在内网或反向代理认证之后。");
        if (cfg.policy == Policies.open()) {
            log.warn("当前策略可能是全放行，仅适用于本地开发。");
        }
        return running;
    }

    /** 运行中的应用句柄：端口、停止与运行时热更新。 */
    public static final class Running {

        private final ConfigurableApplicationContext spring;
        private final Config cfg;
        private final AutoCloseable poolToClose;
        private volatile Ontology ontology;
        private volatile AccessPolicy policy;

        private Running(ConfigurableApplicationContext spring, Config cfg,
                        AutoCloseable poolToClose) {
            this.spring = spring;
            this.cfg = cfg;
            this.poolToClose = poolToClose;
            this.ontology = cfg.ontology == null ? Ontology.empty() : cfg.ontology;
            this.policy = cfg.policy == null ? Policies.denyAll() : cfg.policy;
        }

        public int port() {
            return ((WebServerApplicationContext) spring).getWebServer().getPort();
        }

        public ConfigurableApplicationContext context() {
            return spring;
        }

        public CairnQueryService queryService() {
            return spring.getBean(CairnQueryService.class);
        }

        public Ontology swapOntology(Ontology o) {
            var prev = this.ontology;
            this.ontology = o == null ? Ontology.empty() : o;
            spring.getBean(CairnQueryService.class).swapOntology(this.ontology);
            if (cfg.store != null) {
                var rt = spring.getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class);
                rt.setActive(this.ontology, rt.conceptCheckEnabled());
            }
            return prev;
        }

        public AccessPolicy swapPolicy(AccessPolicy p) {
            var prev = this.policy;
            this.policy = p == null ? Policies.denyAll() : p;
            spring.getBean(CairnQueryService.class).swapPolicy(this.policy);
            if (cfg.store != null) {
                spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                        .swap(this.policy);
            }
            return prev;
        }

        // ── 配置台状态注入（测试与 Main 用）──

        public void setTableCheckConnection(Callable<Connection> supplier) {
            requireStore().getBean(com.liusongbo.cairn.web.service.BusinessDataSource.class)
                    .setTableCheckConnection(supplier);
        }

        public void setBusinessConnections(Function<String, Connection> open,
                                           Function<String, String> dialect) {
            requireStore().getBean(com.liusongbo.cairn.web.service.BusinessDataSource.class)
                    .setBusinessConnections(open, dialect);
        }

        public void setActiveOntology(Ontology o) {
            requireStore().getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class)
                    .setActive(o);
        }

        public void setActiveOntology(Ontology o, boolean published) {
            requireStore().getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class)
                    .setActive(o, published);
        }

        public boolean conceptCheckEnabled() {
            return requireStore().getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class)
                    .conceptCheckEnabled();
        }

        public AccessPolicy activePolicy() {
            return requireStore().getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .checkPolicy();
        }

        public void setPolicyEnforced(boolean enforced) {
            requireStore().getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .setEnforced(enforced);
        }

        public boolean policyEnforced() {
            return requireStore().getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .enforced();
        }

        private ConfigurableApplicationContext requireStore() {
            if (cfg.store == null) {
                throw new IllegalStateException("当前应用没有配置库，配置台不可用");
            }
            return spring;
        }

        public void stop() {
            try {
                spring.close();
            } catch (RuntimeException e) {
                log.warn("关闭 Spring 上下文失败：{}", e.getMessage());
            }
            if (poolToClose != null) {
                try {
                    poolToClose.close();
                } catch (Exception e) {
                    log.warn("关闭连接池失败：{}", e.getMessage());
                }
            }
        }
    }

    /** 启动配置。所有可选字段默认给出安全/测试友好的值。 */
    public static final class Config {
        public int port = 0;
        public ModelStore store;
        public Connection auditConn;
        public String adminDialect = "postgresql";
        public ModelProvider modelProvider = name -> Optional.empty();
        public AccessPolicy policy = Policies.denyAll();
        public Ontology ontology = Ontology.empty();
        public boolean conceptCheckEnabled;
        public boolean policyEnforced = true;
        public QueryRunner runner;
        public AuditSink audit = AuditSink.noop();
        public AutoCloseable poolToClose;
        public SqlDialect queryDialect = SqlDialect.POSTGRESQL;
        public Function<String, Connection> businessOpen;
        public Function<String, String> businessDialect;

        public static Config ofStore(ModelStore store, int port) {
            Config c = new Config();
            c.store = store;
            c.port = port;
            return c;
        }

        public static Config ofModel(SemanticModel model, int port, AccessPolicy policy) {
            Config c = new Config();
            c.port = port;
            c.modelProvider = ModelProvider.of(model);
            c.policy = policy;
            return c;
        }

        public Config auditConn(Connection auditConn) {
            this.auditConn = auditConn;
            return this;
        }

        public Config adminDialect(String dialect) {
            this.adminDialect = dialect;
            return this;
        }

        public Config queryDialect(SqlDialect dialect) {
            this.queryDialect = dialect;
            return this;
        }

        public Config runner(QueryRunner runner) {
            this.runner = runner;
            return this;
        }

        public Config audit(AuditSink audit) {
            this.audit = audit;
            return this;
        }

        public Config poolToClose(AutoCloseable pool) {
            this.poolToClose = pool;
            return this;
        }

        public Config ontology(Ontology ontology) {
            this.ontology = ontology;
            return this;
        }

        public Config conceptCheckEnabled(boolean enabled) {
            this.conceptCheckEnabled = enabled;
            return this;
        }

        public Config policyEnforced(boolean enforced) {
            this.policyEnforced = enforced;
            return this;
        }

        public Config modelProvider(ModelProvider provider) {
            this.modelProvider = provider;
            return this;
        }

        public Config businessConnections(Function<String, Connection> open,
                                          Function<String, String> dialect) {
            this.businessOpen = open;
            this.businessDialect = dialect;
            return this;
        }
    }
}
