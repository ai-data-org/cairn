package com.liusongbo.cairn.web;

import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.config.AdminSpringConfig;
import com.liusongbo.cairn.web.config.CairnAuditConfig;
import com.liusongbo.cairn.web.config.CairnSpringConfig;
import com.liusongbo.cairn.web.config.ModelProvider;
import com.liusongbo.cairn.web.service.CairnQueryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * Cairn 的唯一 Spring 应用：单模式（配置库）、单一 Spring MVC、单一端口。
 *
 * <p>查询端点（{@code /compile}、{@code /query}、{@code /health}、{@code /models}）
 * 与配置台（{@code /api/v1/**}、{@code /console/**}）都在**同一个 Spring 上下文**里，
 * 模型一律来自 Cairn 统一库（{@code CairnModelRepository#published} → {@link
 * com.liusongbo.cairn.web.config.StoreBackedProvider}）。
 *
 * <p>Cairn 自己的库由 {@code spring.datasource.*} 配置，Spring Boot 的
 * {@code DataSourceAutoConfiguration} 负责建连接池。测试与嵌入方可以通过
 * {@link Config#dataSource} 注入一个已准备的数据源。
 */
@Configuration(proxyBeanMethods = false)
@Import({CairnSpringConfig.class, AdminSpringConfig.class, CairnAuditConfig.class})
public class CairnApplication {

    private static final Logger log = LoggerFactory.getLogger(CairnApplication.class);

    /** 启动 Cairn 唯一应用。 */
    public static Running start(Config cfg) {
        if (cfg.dataSource == null) {
            throw new IllegalStateException(
                    "Cairn 需要配置库连接：请设置 spring.datasource.url / SPRING_DATASOURCE_URL，"
                            + "或在 Config 里注入 DataSource。");
        }
        ConfigurableApplicationContext spring = new SpringApplicationBuilder(CairnApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties(
                        "server.port=" + cfg.port,
                        "spring.main.banner-mode=off",
                        "spring.main.allow-bean-definition-overriding=true",
                        "cairn.default-dialect=" + cfg.queryDialect.name(),
                        "cairn.admin-dialect=" + cfg.adminDialect,
                        "cairn.concept-check-enabled=" + cfg.conceptCheckEnabled,
                        "cairn.policy-enforced=" + cfg.policyEnforced)
                .initializers(c -> {
                    // 显式启动参数（端口、方言、开关）优先级最高：
                    // application.yml 与外部配置里即使写了同名项，也以调用方传入为准。
                    var startup = new java.util.LinkedHashMap<String, Object>();
                    startup.put("server.port", cfg.port);
                    startup.put("cairn.default-dialect", cfg.queryDialect.name());
                    startup.put("cairn.admin-dialect", cfg.adminDialect);
                    startup.put("cairn.concept-check-enabled", cfg.conceptCheckEnabled);
                    startup.put("cairn.policy-enforced", cfg.policyEnforced);
                    c.getEnvironment().getPropertySources().addFirst(
                            new org.springframework.core.env.MapPropertySource(
                                    "cairnStartupProperties", startup));
                    var bf = c.getBeanFactory();
                    if (cfg.dataSource != null) {
                        // 覆盖 Spring Boot 自动配置的 DataSource：DAO 都用调用方给的这个
                        // （测试用 H2，或 Main 预读 schema 用的同一个池）。
                        // allow-bean-definition-overriding 让单例注册覆盖自动配置的 bean。
                        bf.registerSingleton("dataSource", cfg.dataSource);
                    }
                    bf.registerSingleton("cairnModelProvider", cfg.modelProvider);
                    bf.registerSingleton("cairnPolicy",
                            cfg.policy == null ? Policies.denyAll() : cfg.policy);
                    bf.registerSingleton("cairnOntology",
                            cfg.ontology == null ? Ontology.empty() : cfg.ontology);
                    if (cfg.runner != null) {
                        bf.registerSingleton("cairnQueryRunner", cfg.runner);
                    }
                })
                .run();

        Running running = new Running(spring, cfg, cfg.poolToClose);
        if (cfg.businessOpen != null) {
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
            var rt = spring.getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class);
            rt.setActive(this.ontology, rt.conceptCheckEnabled());
            return prev;
        }

        public AccessPolicy swapPolicy(AccessPolicy p) {
            var prev = this.policy;
            this.policy = p == null ? Policies.denyAll() : p;
            spring.getBean(CairnQueryService.class).swapPolicy(this.policy);
            spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .swap(this.policy);
            return prev;
        }

        // ── 配置台状态注入（测试用）──

        public void setTableCheckConnection(Callable<Connection> supplier) {
            spring.getBean(com.liusongbo.cairn.web.service.BusinessDataSource.class)
                    .setTableCheckConnection(supplier);
        }

        public void setBusinessConnections(Function<String, Connection> open,
                                           Function<String, String> dialect) {
            spring.getBean(com.liusongbo.cairn.web.service.BusinessDataSource.class)
                    .setBusinessConnections(open, dialect);
        }

        public void setActiveOntology(Ontology o) {
            spring.getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class)
                    .setActive(o);
        }

        public void setActiveOntology(Ontology o, boolean published) {
            spring.getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class)
                    .setActive(o, published);
        }

        public boolean conceptCheckEnabled() {
            return spring.getBean(com.liusongbo.cairn.web.service.OntologyRuntime.class)
                    .conceptCheckEnabled();
        }

        public AccessPolicy activePolicy() {
            return spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .checkPolicy();
        }

        public void setPolicyEnforced(boolean enforced) {
            spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .setEnforced(enforced);
        }

        public boolean policyEnforced() {
            return spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .enforced();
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

    /**
     * 启动配置。所有可选字段默认给出安全/测试友好的值。
     *
     * <p>{@link #dataSource} 可以是测试准备好的数据源；生产/命令行启动时
     * 由 {@code Main} 从 {@code spring.datasource.*} 构造池后传入（或直接由
     * Spring Boot 自动配置）。
     */
    public static final class Config {
        public int port = 0;
        public DataSource dataSource;
        public String dataSourceUrl = "";
        public String dataSourceUser = "";
        public String dataSourcePassword = "";
        public String adminDialect = "postgresql";
        public ModelProvider modelProvider = name -> Optional.empty();
        public AccessPolicy policy = Policies.denyAll();
        public Ontology ontology = Ontology.empty();
        public boolean conceptCheckEnabled;
        public boolean policyEnforced = true;
        public QueryRunner runner;
        public AutoCloseable poolToClose;
        public SqlDialect queryDialect = SqlDialect.POSTGRESQL;
        public Function<String, Connection> businessOpen;
        public Function<String, String> businessDialect;

        /** 测试用：从一个已建好表的 H2 DataSource 启动完整应用。 */
        public static Config ofDataSource(DataSource dataSource, int port) {
            Config c = new Config();
            c.dataSource = dataSource;
            c.port = port;
            return c;
        }

        /**
         * 仅测试用：单模型（不读库里已发布版本）。
         *
         * <p>合库后生产路径已经没有文件模型模式；但查询层的端到端测试
         * 仍需要「给定一个模型 + 策略」直接起服务。它会自动建一个内存 H2
         * 库作为 Cairn 库（空表结构），模型由内存里的 provider 提供。
         */
        /**
         * 仅测试用：单模型（不读库里已发布版本）。
         *
         * <p>合库后生产路径只有配置库模式；查询层的端到端测试用这个直接指定
         * 模型与策略，同时仍需通过 {@link #dataSource(DataSource)} 提供一个
         * Cairn 库（测试用内存 H2）。
         */
        public static Config ofModel(SemanticModel model, int port, AccessPolicy policy) {
            Config c = new Config();
            c.port = port;
            c.modelProvider = ModelProvider.of(model);
            c.policy = policy;
            return c;
        }

        public Config dataSource(DataSource dataSource) {
            this.dataSource = dataSource;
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

        /** 供测试注册到 Spring 的数据源 Bean（Mapper / Repository 依赖它）。 */
        public List<DataSource> dataSources() {
            var out = new ArrayList<DataSource>();
            if (dataSource != null) {
                out.add(dataSource);
            }
            return out;
        }
    }
}
