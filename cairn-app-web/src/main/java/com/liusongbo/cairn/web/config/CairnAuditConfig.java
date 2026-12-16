package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.audit.MybatisAuditSink;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;

/**
 * 审计写入器的 Spring 配置。
 *
 * <p>合库后审计表 {@code cairn_audit} 与配置表在同一个库（ADR-0035），
 * 写入器直接复用 Spring Boot 统一管理的 {@link javax.sql.DataSource}，
 * 不再单独建审计连接池。
 */
@Configuration(proxyBeanMethods = false)
public class CairnAuditConfig {

    private static final Logger log = LoggerFactory.getLogger(CairnAuditConfig.class);

    /**
     * 审计写入器：连接池不可用或写库持续失败时，由调用方按需降级。
     *
     * <p>这里不在启动时探测连接 —— {@code DataSourceAutoConfiguration} 已经
     * 负责建池，写失败由 {@link MybatisAuditSink#record} 记日志。
     */
    @Bean
    @ConditionalOnMissingBean(AuditSink.class)
    public AuditSink auditSink(CairnAuditMapper mapper, CairnProperties props) {
        Set<String> fields = props.audit().sensitiveFieldSet();
        log.info("审计写入 Cairn 统一库，脱敏字段：{}", fields);
        return new MybatisAuditSink(mapper, fields);
    }
}
