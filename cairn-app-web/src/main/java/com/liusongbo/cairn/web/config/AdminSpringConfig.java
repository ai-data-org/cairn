package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.web.controller.CairnQueryController;
import com.liusongbo.cairn.web.service.CairnQueryService;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;

/**
 * 配置台端点的组件扫描：控制器在 {@code controller} 包，业务在 {@code service} 包。
 *
 * <p>本类只负责扫描，不加 {@code @EnableAutoConfiguration} 也不导入异常处理器 ——
 * 它由 {@link com.liusongbo.cairn.web.CairnApplication} 与查询配置一起被导入，
 * 自动配置与 {@code GlobalExceptionHandler} 由 {@link CairnSpringConfig} 提供。
 */
@Configuration(proxyBeanMethods = false)
@Import(AdminBeans.class)
@ComponentScan(basePackages = {
        "com.liusongbo.cairn.web.controller",
        "com.liusongbo.cairn.web.service"
}, excludeFilters = @ComponentScan.Filter(
        type = FilterType.ASSIGNABLE_TYPE,
        classes = {CairnQueryController.class, CairnQueryService.class}))
public class AdminSpringConfig {
}
