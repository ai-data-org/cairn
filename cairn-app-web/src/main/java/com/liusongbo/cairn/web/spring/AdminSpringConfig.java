package com.liusongbo.cairn.web.spring;

import com.liusongbo.cairn.web.GlobalExceptionHandler;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * 配置台的 Spring 装配。
 *
 * <p>控制器在 {@code controller} 包，业务在 {@code service} 包，
 * 共享状态由 {@code AdminServer.start()} 以 {@code cairnAdminContext}
 * 单例注入。这里只做组件扫描与统一异常处理。
 */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import(GlobalExceptionHandler.class)
@org.springframework.context.annotation.ComponentScan(basePackages = {
        "com.liusongbo.cairn.web.controller",
        "com.liusongbo.cairn.web.service"
})
public class AdminSpringConfig {
}
