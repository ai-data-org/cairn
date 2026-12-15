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
    public DataSourceStore dataSourceStore(ModelStore store) {
        return new DataSourceStore(store.connection());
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
}
