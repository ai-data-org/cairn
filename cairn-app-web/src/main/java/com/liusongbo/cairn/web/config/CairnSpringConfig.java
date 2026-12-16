package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.web.GlobalExceptionHandler;
import com.liusongbo.cairn.web.controller.CairnQueryController;
import com.liusongbo.cairn.web.service.CairnQueryService;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;

/**
 * 查询服务的 Spring 配置。
 *
 * <h2>为什么所有 bean 都带 {@code @ConditionalOnMissingBean}</h2>
 *
 * <p>这个配置有两种被使用的方式：
 *
 * <ol>
 *   <li><b>独立运行</b>（{@code cairn serve}）：由 {@link
 *       com.liusongbo.cairn.web.Main} 从环境变量造出模型、策略、数据源，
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
// **只扫查询端点**与全局异常处理。配置台的控制器/服务由 AdminSpringConfig 扫描，
// 统一应用（CairnApplication）会同时导入两者；文件模式只需要本类。
@Import(GlobalExceptionHandler.class)
@ComponentScan(basePackageClasses = CairnQueryController.class,
        useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = {CairnQueryController.class}))
public class CairnSpringConfig {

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
     * 默认审计：写日志。
     *
     * <p>不写库不是偷懒 —— 没配审计库时写库必然失败，而审计失败
     * 不该让查询失败（ADR-0009）。写日志至少留下了痕迹。
     */
    @Bean
    @ConditionalOnMissingBean
    public AuditSink auditSink() {
        return AuditSink.stderr();
    }
}
