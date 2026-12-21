package com.liusongbo.cairn.web.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.SessionRepository;
import org.springframework.session.config.annotation.web.http.EnableSpringHttpSession;
import org.springframework.session.data.redis.config.ConfigureRedisAction;
import org.springframework.session.data.redis.config.annotation.web.http.EnableRedisHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IAM 模式下的会话存储（阶段 2）。
 *
 * <h2>为什么显式声明注解，而不是靠自动装配</h2>
 *
 * <p>Spring Boot 4 把 Spring Session 自动配置拆成独立模块，仅 classpath 上有
 * {@code spring-session-data-redis} 不会让会话落到 Redis。这里用
 * {@code @EnableRedisHttpSession} 显式接入。
 *
 * <h2>Redis 与测试内存的切换</h2>
 *
 * <p>{@code cairn.iam.session-store=redis}（默认）→ Redis 会话；
 * {@code =memory} → {@link MapSessionRepository}（测试/单机无 Redis），
 * 不依赖 Redis 连接工厂。
 *
 * <h2>Cookie</h2>
 *
 * <p>名字 {@code CAIRN_SESSION}（与 IAM 的 {@code IAM_SESSION} 区分：Cookie 不区分端口）。
 * {@code HttpOnly}、{@code SameSite=Lax}、{@code Path=/}；HTTPS 下由容器/反代加 Secure。
 */
public final class IamSessionConfiguration {

    public static final String COOKIE_NAME = "CAIRN_SESSION";
    public static final String SESSION_NAMESPACE = "cairn:session";

    private IamSessionConfiguration() {
    }

    static CookieSerializer cookieSerializer() {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookieName(COOKIE_NAME);
        serializer.setCookiePath("/");
        serializer.setUseHttpOnlyCookie(true);
        serializer.setSameSite("Lax");
        return serializer;
    }

    /** Redis 会话（默认）。 */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "cairn.iam.session-store", havingValue = "redis", matchIfMissing = true)
    @EnableRedisHttpSession(maxInactiveIntervalInSeconds = 30 * 60, redisNamespace = SESSION_NAMESPACE)
    public static class RedisSessionConfig {

        @Bean
        public CookieSerializer cookieSerializer() {
            return IamSessionConfiguration.cookieSerializer();
        }

        /**
         * 不执行 {@code CONFIG SET notify-keyspace-events}。
         * 托管 Redis 常禁用 CONFIG 命令，启动时执行会直接失败。
         */
        @Bean
        public ConfigureRedisAction configureRedisAction() {
            return ConfigureRedisAction.NO_OP;
        }
    }

    /** 内存会话（测试/单机无 Redis）。 */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "cairn.iam.session-store", havingValue = "memory")
    @EnableSpringHttpSession
    public static class MemorySessionConfig {

        @Bean
        public CookieSerializer cookieSerializer() {
            return IamSessionConfiguration.cookieSerializer();
        }

        @Bean
        public SessionRepository<?> sessionRepository() {
            var repo = new MapSessionRepository(new ConcurrentHashMap<>());
            repo.setDefaultMaxInactiveInterval(Duration.ofMinutes(30));
            return repo;
        }
    }
}
