package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.audit.AuditQuery;
import com.liusongbo.cairn.web.audit.AuditSamples;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.audit.LegacyAuditMigration;
import com.liusongbo.cairn.web.audit.MybatisAuditSink;
import com.liusongbo.cairn.web.http.GlobalExceptionHandler;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import com.liusongbo.cairn.web.service.CairnQueryService;
import com.liusongbo.cairn.web.service.HealthWatch;
import com.liusongbo.cairn.web.service.ModelProvider;
import com.liusongbo.cairn.web.util.LocalMasterKeyCipher;
import com.liusongbo.cairn.web.util.SchemaInitializer;
import com.liusongbo.cairn.web.util.SecretCipher;
import com.liusongbo.cairn.web.util.CairnSeed;
import org.mybatis.spring.annotation.MapperScan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import javax.sql.DataSource;
import java.util.Set;

/**
 * 查询服务的 Spring 配置。
 *
 * <h2>为什么所有 bean 都带 {@code @ConditionalOnMissingBean}</h2>
 *
 * <p>这个配置有两种被使用的方式：
 *
 * <ol>
 *   <li><b>独立运行</b>（{@code cairn serve}）：由 {@link
 *       com.liusongbo.cairn.web.bootstrap.Main} 从环境变量造出模型、策略、数据源，
 *       再通过 {@code SpringApplicationBuilder} 的 initializer 注册成单例。</li>
 *   <li><b>嵌入</b>到别人的 Spring 应用里：对方已有自己的 ModelProvider /
 *       AccessPolicy / 数据源 bean，我们不该覆盖。</li>
 * </ol>
 *
 * <p>{@code @ConditionalOnMissingBean} 让第二种情况能「用你的，不用我的」——
 * 这是把 Cairn 做成可嵌入组件的前提。
 */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableConfigurationProperties(CairnProperties.class)
// 只扫 mapper 子包：扫到 service 接口会被 MyBatis 误注册成 Mapper
@MapperScan({"com.liusongbo.cairn.web.mapper"})
@Import({GlobalExceptionHandler.class, CairnSecurityConfig.class, CairnIamConfig.class,
        CairnPermissionConfig.class,
        com.liusongbo.cairn.mcp.CairnHttpMcpConfig.class})
@ComponentScan(basePackages = {
        "com.liusongbo.cairn.web.controller",
        "com.liusongbo.cairn.web.service"
})
public class CairnSpringConfig {

    private static final Logger log = LoggerFactory.getLogger(CairnSpringConfig.class);

    /**
     * 查询服务本体：把模型来源、策略、执行器、审计与方言装在一起。
     *
     * <p>参数全部是接口，由上面的 {@code @ConditionalOnMissingBean}
     * 提供默认实现，或由嵌入方自己注册。
     */
    @Bean
    @ConditionalOnMissingBean
    public CairnQueryService cairnQueryService(ModelProvider modelProvider,
                                               AccessPolicy accessPolicy,
                                               Ontology ontology,
                                               org.springframework.beans.factory.ObjectProvider<com.liusongbo.cairn.exec.QueryRunner> runner,
                                               AuditSink auditSink,
                                               @Value("${cairn.default-dialect:postgresql}") String dialect) {
        return new CairnQueryService(modelProvider, accessPolicy, ontology,
                runner.getIfAvailable(), auditSink, SqlDialect.of(dialect));
    }

    /**
     * 默认的查询执行器：基于 {@link com.liusongbo.cairn.web.service.DataSourceRuntime}
     * 的可热替换数据源表。指定了 {@code Config#runner} 时由调用方注册同名单例覆盖。
     */
    @Bean
    @ConditionalOnMissingBean
    public com.liusongbo.cairn.exec.QueryRunner cairnQueryRunner(
            com.liusongbo.cairn.web.service.DataSourceRuntime runtime) {
        return runtime.runner();
    }

    /**
     * 默认的模型来源：**空**，即「任何模型都没有已发布版本」。
     *
     * <p>不能给一个「猜」出来的默认 —— 猜错的后果是拿错误的模型算数字。
     * 空来源会让所有查询返回 409，这是可见的失败，符合 ADR-0007 的精神。
     */
    @Bean
    @ConditionalOnMissingBean
    public ModelProvider modelProvider() {
        return name -> java.util.Optional.empty();
    }

    /**
     * 默认策略：**全拒**。
     *
     * <p>与 {@link Policies#denyAll()} 同一个理由（ADR-0007）：
     * 漏配策略时全拒，至少是可见的报错，不会安静地越权。
     */
    @Bean
    @ConditionalOnMissingBean
    public AccessPolicy accessPolicy() {
        return Policies.denyAll();
    }

    /** 默认本体：空。闭包退化成「只有自己」，层级筛选仍然能用（只是不展开）。 */
    @Bean
    @ConditionalOnMissingBean
    public Ontology ontology() {
        return Ontology.empty();
    }

    /**
     * 审计写入器：Cairn 统一库 {@code cairn_audit}（ADR-0035）。
     *
     * <p>写失败由 {@link MybatisAuditSink#record} 记日志，不阻断查询。
     */
    @Bean
    @ConditionalOnMissingBean(AuditSink.class)
    public AuditSink auditSink(CairnAuditMapper mapper, CairnProperties props) {
        Set<String> fields = props.audit().sensitiveFieldSet();
        log.info("审计写入 Cairn 统一库，脱敏字段：{}", fields);
        return new MybatisAuditSink(mapper, fields);
    }


    // ── Cairn 统一库：主密钥 / 启动初始化 ──

    @Bean
    public HealthWatch healthWatch(
            com.liusongbo.cairn.web.mapper.CairnHealthSnapshotMapper mapper) {
        return new HealthWatch(mapper);
    }

    @Bean
    public AuditQuery auditQuery(com.liusongbo.cairn.web.mapper.CairnAuditMapper mapper) {
        return new AuditQuery(mapper);
    }

    @Bean
    public AuditSamples auditSamples(com.liusongbo.cairn.web.mapper.CairnAuditMapper mapper) {
        return new AuditSamples(mapper);
    }

    /**
     * 启动时确保 Cairn 统一库的表结构就绪（含审计表，见 ADR-0035），
     * 并补齐默认模型。
     *
     * <p>作为 ApplicationRunner 在任何请求进来之前执行；失败则启动失败 ——
     * 库结构不对时继续启动只会让第一个请求拿到 500。
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public ApplicationRunner cairnSchemaInitializer(
            DataSource dataSource,
            com.liusongbo.cairn.web.mapper.CairnModelMapper models,
            com.liusongbo.cairn.web.mapper.CairnModelVersionMapper versions) {
        return args -> {
            try {
                SchemaInitializer.ensureSchema(dataSource);
                CairnSeed.ensureDefaultModel(models, versions);
                log.info("Cairn 库表结构已就绪");
            } catch (Exception e) {
                throw new IllegalStateException("初始化 Cairn 库表失败：" + e.getMessage(), e);
            }
        };
    }

    /**
     * 旧独立审计库 → Cairn 统一库的一次性数据迁移（ADR-0035）。
     *
     * <p>配置了 {@code CAIRN_LEGACY_AUDIT_JDBC_URL}（及可选 USER / PASSWORD）
     * 时启动自动迁移，按 trace_id 幂等去重。未配置时什么都不做。
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 10)
    public ApplicationRunner cairnLegacyAuditMigration(DataSource dataSource) {
        return args -> {
            String url = System.getenv("CAIRN_LEGACY_AUDIT_JDBC_URL");
            if (url == null || url.isBlank()) {
                return;
            }
            String user = System.getenv("CAIRN_LEGACY_AUDIT_JDBC_USER");
            String password = System.getenv("CAIRN_LEGACY_AUDIT_JDBC_PASSWORD");
            try {
                var result = LegacyAuditMigration.migrate(dataSource, url, user, password);
                log.info("旧审计数据迁移：扫描 {}，迁入 {}，跳过 {}",
                        result.scanned(), result.inserted(), result.skipped());
            } catch (Exception e) {
                // 迁移失败不阻止启动，但要响亮地报出来
                log.error("旧审计数据迁移失败（源库 {}）：{}", url, e.getMessage(), e);
            }
        };
    }

    /**
     * 多实例运行态同步：请求进入前先比较库里状态并热替换（见 {@link ClusterSync}）。
     *
     * <p>只拦查询、配置台 API 与 MCP HTTP/SSE；静态资源与健康检查等不走这里。
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<ClusterSyncFilter>
            cairnClusterSyncFilter(com.liusongbo.cairn.web.service.ClusterSync clusterSync) {
        var reg = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new ClusterSyncFilter(clusterSync));
        reg.addUrlPatterns("/query", "/compile", "/models", "/api/v1/*",
                "/mcp", "/mcp/message", "/sse");
        reg.setName("cairnClusterSyncFilter");
        // 在 Spring Security 过滤链（-100）之后执行，未认证请求不触发同步
        reg.setOrder(0);
        return reg;
    }

    @Bean
    @ConditionalOnMissingBean
    public SecretCipher secretCipher(CairnProperties props) {
        var s = props.secret();
        var configured = s.masterKey().isBlank() && s.masterKeyFile().isBlank()
                && System.getenv("CAIRN_MASTER_KEY") == null
                && System.getenv("CAIRN_MASTER_KEY_FILE") == null;
        if (configured) {
            log.warn("未配置主密钥（CAIRN_MASTER_KEY / CAIRN_MASTER_KEY_FILE），"
                    + "无法保存或解密数据源密码。数据源注册表只读可用。");
        }
        return LocalMasterKeyCipher.fromConfig(s.masterKey(), s.masterKeyFile());
    }



}
