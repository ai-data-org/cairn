package com.liusongbo.cairn.web.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 配置台各领域存储 bean：统一从注入的 {@link ModelStore} 的配置库连接构造。 */
@Configuration(proxyBeanMethods = false)
public class AdminBeans {

    @Bean
    public OntologyStore ontologyStore(ModelStore store) {
        return new OntologyStore(store.connection());
    }

    @Bean
    public AccessPolicyStore accessPolicyStore(ModelStore store) {
        return new AccessPolicyStore(store.connection());
    }

    @Bean
    public DataSourceStore dataSourceStore(ModelStore store, CairnProperties props) {
        return new DataSourceStore(store.connection(), props.pool());
    }

    @Bean
    public MetricOwnerStore metricOwnerStore(ModelStore store) {
        return new MetricOwnerStore(store.connection());
    }

    @Bean
    public CommentStore commentStore(ModelStore store) {
        return new CommentStore(store.connection());
    }

    @Bean
    public HealthWatch healthWatch(ModelStore store) {
        return new HealthWatch(store.connection());
    }

    /** 审计查询 DAO。连接可为 null（未配置审计库），由调用方按 {@code configured()} 判断。 */
    @Bean
    public AuditQuery auditQuery(AuditReadConnection conn) {
        return new AuditQuery(conn.connection());
    }

    /** 审计回放样本 DAO。连接可为 null（未配置审计库）。 */
    @Bean
    public AuditSamples auditSamples(AuditReadConnection conn) {
        return new AuditSamples(conn.connection());
    }
}
