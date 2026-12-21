package com.liusongbo.cairn.web;

import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.config.CairnSpringConfig;
import com.liusongbo.cairn.web.service.ModelProvider;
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
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Function;
import com.liusongbo.cairn.web.service.BusinessDataSource;
import com.liusongbo.cairn.web.service.OntologyRuntime;
import com.liusongbo.cairn.web.service.PolicyRuntime;
import com.liusongbo.cairn.web.service.StoreBackedProvider;

/**
 * Cairn 的唯一 Spring 应用：单模式（配置库）、单一 Spring MVC、单一端口。
 *
 * <p>查询端点（{@code /compile}、{@code /query}、{@code /health}、{@code /models}）
 * 与配置台（{@code /api/v1/**}、{@code /console/**}）都在**同一个 Spring 上下文**里，
 * 模型一律来自 Cairn 统一库（{@code StoreBackedProvider} → {@link
 * com.liusongbo.cairn.web.service.StoreBackedProvider}）。
 *
 * <p>Cairn 自己的库由 {@code spring.datasource.*} 配置，Spring Boot 的
 * {@code DataSourceAutoConfiguration} 负责建连接池。测试与嵌入方可以通过
 * {@link Config#dataSource} 注入一个已准备的数据源。
 */
@Configuration(proxyBeanMethods = false)
@Import(CairnSpringConfig.class)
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
                        "cairn.policy-enforced=" + cfg.policyEnforced,
                        "cairn.iam.enabled=" + cfg.iamEnabled)
                .initializers(c -> {
                    // 显式启动参数（端口、方言、开关）优先级最高：
                    // application.yml 与外部配置里即使写了同名项，也以调用方传入为准。
                    var startup = new java.util.LinkedHashMap<String, Object>();
                    startup.put("server.port", cfg.port);
                    startup.put("cairn.default-dialect", cfg.queryDialect.name());
                    startup.put("cairn.admin-dialect", cfg.adminDialect);
                    startup.put("cairn.concept-check-enabled", cfg.conceptCheckEnabled);
                    startup.put("cairn.policy-enforced", cfg.policyEnforced);
                    startup.put("cairn.iam.enabled", cfg.iamEnabled);
                    if (!cfg.iamEnabled) {
                        // IAM 关闭（默认）：不建 Redis 连接与内省/OAuth 自动配置，
                        // 也不生成默认内存用户；行为与旧版完全一致
                        startup.put("spring.autoconfigure.exclude",
                                "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration,"
                                        + "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration,"
                                        + "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration,"
                                        + "org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration,"
                                        + "org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration,"
                                        + "org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration,"
                                        + "org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration,"
                                        + "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration,"
                                        + "org.springframework.boot.data.redis.autoconfigure.health.DataRedisHealthContributorAutoConfiguration,"
                                        + "org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration,"
                                        + "org.springframework.boot.data.redis.autoconfigure.health.DataRedisReactiveHealthContributorAutoConfiguration,"
                                        + "org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration");
                    }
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
                    if (cfg.introspector != null) {
                        // 测试/嵌入用：替换真实的 IamIntrospector
                        bf.registerSingleton("iamIntrospector", cfg.introspector);
                    }
                    bf.registerSingleton("cairnPolicy",
                            cfg.policy == null ? Policies.denyAll() : cfg.policy);
                    bf.registerSingleton("cairnOntology",
                            cfg.ontology == null ? Ontology.empty() : cfg.ontology);
                    if (cfg.runner != null) {
                        // 调用方显式注入的执行器：原样使用（不热替换）。
                        // 未注入时由 CairnSpringConfig 的 cairnQueryRunner bean 提供
                        // DataSourceRuntime.runner()（可热替换；空数据源时 /query 返回 503）。
                        bf.registerSingleton("cairnQueryRunner", cfg.runner);
                    }
                })
                .run();

        // 数据源运行时：装入启动配置（若调用方给了 runner 则沿用其数据源表），
        // 再从注册表加载并开启热更新。
        var runtime = spring.getBean(com.liusongbo.cairn.web.service.DataSourceRuntime.class);
        if (cfg.businessOpen != null) {
            // 嵌入方（测试/调用方）显式注入业务数据源：沿用，不接管发布校验
            spring.getBean(com.liusongbo.cairn.web.service.BusinessDataSource.class)
                    .setBusinessConnections(cfg.businessOpen, cfg.businessDialect);
        }
        if (cfg.runner != null) {
            // 调用方显式给了执行器：查询执行用它自己的数据源表（不热替换），
            // 运行态（发布校验/方言/默认数据源）以它为起点。
            runtime.seed(cfg.runner);
        } else {
            // 默认：数据源由注册表 + 环境变量回落驱动，配置台变更时热替换
            runtime.initialize();
        }
        var queryService = spring.getBean(CairnQueryService.class);
        runtime.addReloadListener(rt -> queryService.swapDefaultDialect(rt.activeSqlDialect()));
        queryService.swapDefaultDialect(runtime.activeSqlDialect());
        Running running = new Running(spring, cfg, cfg.poolToClose);

        log.info("Cairn 监听 :{}（查询 /compile /query /health 与配置台 /api/v1/** /console/**）",
                running.port());
        if (cfg.iamEnabled) {
            log.info("IAM 认证已启用：Bearer 内省 + 浏览器 OAuth2(PKCE) 会话（/bff/login）");
        } else {
            log.warn("本服务不做认证，配置台亦无登录。必须部署在内网或反向代理认证之后。");
        }
        if (cfg.policy == Policies.open()) {
            log.warn("当前策略可能是全放行，仅适用于本地开发。");
        }
        return running;
    }

    /** 运行中的应用句柄：端口、停止与运行时热更新。 */
    public static final class Running {

        private final ConfigurableApplicationContext spring;
        private final AutoCloseable poolToClose;
        private volatile Ontology ontology;
        private volatile AccessPolicy policy;

        private Running(ConfigurableApplicationContext spring, Config cfg,
                        AutoCloseable poolToClose) {
            this.spring = spring;
            this.poolToClose = poolToClose;
            this.ontology = cfg.ontology == null ? Ontology.empty() : cfg.ontology;
            this.policy = cfg.policy == null ? Policies.denyAll() : cfg.policy;
        }

        public int port() {
            return ((WebServerApplicationContext) spring).getWebServer().getPort();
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

        public AccessPolicy activePolicy() {
            return spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .checkPolicy();
        }

        public void setPolicyEnforced(boolean enforced) {
            spring.getBean(com.liusongbo.cairn.web.service.PolicyRuntime.class)
                    .setEnforced(enforced);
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
        /** 是否启用 iam-platform 认证（测试/嵌入可显式开关）。 */
        public boolean iamEnabled;
        /** 测试用：替换真实的 IamIntrospector。 */
        public com.liusongboyy.iam.client.IamIntrospector introspector;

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
         * <p>查询层的端到端测试用这个直接指定模型与策略，同时仍需通过
         * {@link #dataSource(DataSource)} 提供一个 Cairn 库（测试用内存 H2）。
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

        public Config runner(QueryRunner runner) {
            this.runner = runner;
            return this;
        }

        public Config iamEnabled(boolean enabled) {
            this.iamEnabled = enabled;
            return this;
        }

        public Config introspector(com.liusongboyy.iam.client.IamIntrospector introspector) {
            this.introspector = introspector;
            return this;
        }
    }
}
