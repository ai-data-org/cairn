package com.liusongbo.cairn.web.config;

import com.liusongboyy.iam.client.IamPermissionReporter;
import com.liusongbo.cairn.web.security.CairnPermissionReporter;
import com.liusongbo.cairn.web.security.PermissionChecker;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 功能权限判定与上报的装配（阶段 3）。
 *
 * <p>两个 bean 始终注册：
 * <ul>
 *   <li>{@code @perm}（{@link PermissionChecker}）：{@code @PreAuthorize} 表达式引用它。
 *       真正的方法级拦截只在 {@link CairnIamConfig} 的 {@code @EnableMethodSecurity}
 *       存在时生效（即 {@code cairn.iam.enabled=true}）；关闭时清单/检查器惰性存在，
 *       行为与旧版完全一致。</li>
 *   <li>{@link CairnPermissionReporter}：启动时上报清单。没有配置上报客户端
 *       （IAM 关闭或缺少服务客户端密钥）时只打一条 INFO 跳过，不影响启动。</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class CairnPermissionConfig {

    @Bean("perm")
    public PermissionChecker permissionChecker(CairnProperties props) {
        return new PermissionChecker(props.iam().enabled());
    }

    @Bean
    public CairnPermissionReporter cairnPermissionReporter(
            ObjectProvider<IamPermissionReporter> reporter,
            @Value("${cairn.version:unknown}") String appVersion) {
        return new CairnPermissionReporter(reporter, appVersion);
    }
}
