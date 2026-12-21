package com.liusongbo.cairn.web.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * IAM 关闭（默认）时的安全配置：一条全放行的过滤链。
 *
 * <p>默认模式保持旧的 {@code X-Cairn-*} 头身份与无登录配置台 —— 这些行为
 * 被现有测试与离线嵌入依赖。部署时必须放在内网或反向代理认证之后
 * （启动日志里有 WARN 提醒）。
 *
 * <p>必须有这条链，是为了压掉 Spring Boot 自动配置的默认安全链
 * （表单登录/HTTP Basic/随机密码），同时把默认用户生成也压掉。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cairn.iam.enabled", havingValue = "false", matchIfMissing = true)
@EnableWebSecurity
public class CairnSecurityConfig {

    @Bean
    @ConditionalOnMissingBean(SecurityFilterChain.class)
    public SecurityFilterChain cairnOpenSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(csrf -> csrf.disable())
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable());
        return http.build();
    }
}
