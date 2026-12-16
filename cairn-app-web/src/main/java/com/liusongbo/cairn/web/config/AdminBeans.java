package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.web.audit.LegacyAuditMigration;
import com.liusongbo.cairn.web.secret.LocalMasterKeyCipher;
import com.liusongbo.cairn.web.secret.SecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import javax.sql.DataSource;

/**
 * Cairn 统一库的持久化 bean（MyBatis-Plus Mapper 由 {@code @MapperScan} 提供）。
 *
 * <p>所有 Repository 都拿同一个 Spring Boot 自动配置的 {@link DataSource}
 * （{@code spring.datasource.*}）。这里只装配仓库、主密钥、审计写入器、
 * 启动时的建表与旧审计迁移。
 */
@Configuration(proxyBeanMethods = false)
public class AdminBeans {

    private static final Logger log = LoggerFactory.getLogger(AdminBeans.class);

    @Bean
    public CairnModelRepository cairnModelRepository(
            com.liusongbo.cairn.web.mapper.CairnModelMapper models,
            com.liusongbo.cairn.web.mapper.CairnModelVersionMapper versions,
            com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper releases) {
        return new CairnModelRepository(models, versions, releases);
    }

    @Bean
    public CairnOntologyRepository cairnOntologyRepository(
            com.liusongbo.cairn.web.mapper.CairnOntologyMapper ontologies,
            com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper versions) {
        return new CairnOntologyRepository(ontologies, versions);
    }

    @Bean
    public CairnPolicyRepository cairnPolicyRepository(
            com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper mapper) {
        return new CairnPolicyRepository(mapper);
    }

    @Bean
    public CairnMetricOwnerRepository cairnMetricOwnerRepository(
            com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper mapper) {
        return new CairnMetricOwnerRepository(mapper);
    }

    @Bean
    public CairnCommentRepository cairnCommentRepository(
            com.liusongbo.cairn.web.mapper.CairnCommentMapper mapper) {
        return new CairnCommentRepository(mapper);
    }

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
    public ApplicationRunner cairnSchemaInitializer(DataSource dataSource,
                                                   CairnModelRepository models) {
        return args -> {
            try {
                SchemaInitializer.ensureSchema(dataSource);
                models.ensureDefaultModel();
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

    @Bean
    public CairnDataSourceRepository cairnDataSourceRepository(
            com.liusongbo.cairn.web.mapper.CairnDataSourceMapper mapper,
            CairnProperties props, SecretCipher cipher) {
        return new CairnDataSourceRepository(mapper, props, cipher);
    }

}
