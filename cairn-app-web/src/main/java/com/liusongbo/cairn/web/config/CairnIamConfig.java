package com.liusongbo.cairn.web.config;

import com.liusongboyy.iam.client.IamIntrospector;
import com.liusongboyy.iam.client.IamPermissionReporter;
import com.liusongbo.cairn.web.security.IamDataScopeClient;
import com.liusongbo.cairn.web.security.IamDataScopeGate;
import com.liusongbo.cairn.web.service.CairnQueryService;
import com.liusongbo.cairn.web.controller.BffController;
import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.web.security.CairnSecurityJson;
import com.liusongbo.cairn.web.security.IamAuthorities;
import com.liusongbo.cairn.web.security.IamPrincipalMapper;
import com.liusongbo.cairn.web.security.IamSessionConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.client.OAuth2LoginConfigurer;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistration.ClientSettings;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthenticationMethod;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * iam-platform 接入的安全配置（阶段 1：Bearer 资源服务器；阶段 2：浏览器 BFF 登录；
 * 阶段 3：功能权限）。
 *
 * <h2>只在 {@code cairn.iam.enabled=true} 时生效</h2>
 *
 * <p>默认关闭时 {@link CairnSecurityConfig} 提供全放行链，保持旧的
 * {@code X-Cairn-*} 头模式与现有测试不变。
 *
 * <h2>两条认证路径</h2>
 *
 * <ul>
 *   <li><b>浏览器</b>：授权码 + PKCE（{@code oauth2Login}），令牌只留服务端，
 *       浏览器只有 {@code CAIRN_SESSION} 会话 Cookie；{@code /bff/me} 读会话。</li>
 *   <li><b>脚本/服务</b>：{@code Authorization: Bearer <opaque token>} 经
 *       {@link IamIntrospector} 内省（{@code /iam/principal}），缓存 30 秒。</li>
 * </ul>
 *
 * <h2>IAM 端点写字面量</h2>
 *
 * <p>不用 {@code issuer-uri}/discovery：IAM 未启动时启动期拉取失败会让应用起不来。
 * 四个端点直接来自 {@code cairn.iam.base-url}。
 *
 * <h2>功能权限（阶段 3）</h2>
 *
 * <p>{@code @EnableMethodSecurity} 只在本配置生效时开启：控制器上的
 * {@code @PreAuthorize("@perm.has('cairn.…')")} 判定走
 * {@link com.liusongbo.cairn.web.security.PermissionChecker}，读内省注入的
 * {@code PERM_*} authority（与 IAM 侧 {@code /iam/principal} 同源）。
 * 新权限码由 {@code CairnPermissionReporter} 启动时上报；上报用的
 * {@link IamPermissionReporter} 需要服务客户端密钥，缺失时返回 {@code null}，
 * 上报器会跳过（不让本地无 IAM 场景多出告警）。
 *
 * <h2>{@link IamIntrospector} 返回具体类型</h2>
 *
 * <p>Boot 4 的 reactive 内省自动配置按 {@code OpaqueTokenIntrospector} 接口类型
 * 判断是否已有用户实现；bean 方法返回具体类型可避免它误触发（WebMVC 类路径没有
 * {@code BodyInserter}）。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cairn.iam.enabled", havingValue = "true")
@EnableWebSecurity
@EnableMethodSecurity
@Import({IamSessionConfiguration.RedisSessionConfig.class, IamSessionConfiguration.MemorySessionConfig.class})
public class CairnIamConfig {

    private static final Logger log = LoggerFactory.getLogger(CairnIamConfig.class);

    public static final String REGISTRATION_ID = "iam";

    /** 登录入口：302 到 Spring Security 的授权端点。 */
    public static final String LOGIN_URL = "/bff/login";
    /** 回调地址：与 IAM 应用登记里的 redirect_uri 一致。 */
    public static final String CALLBACK_URL = "/bff/callback";

    @Bean
    @ConditionalOnMissingBean(IamIntrospector.class)
    public IamIntrospector iamIntrospector(CairnProperties props,
                                           ObjectProvider<StringRedisTemplate> redisProvider) {
        var iam = props.iam();
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        log.info("IAM 令牌内省：base-url={}，缓存={}s，Redis 缓存={}",
                iam.baseUrl(), iam.introspectCacheSeconds(), redis != null);
        return new IamIntrospector(iam.baseUrl(), redis,
                Duration.ofSeconds(iam.introspectCacheSeconds()));
    }

    /**
     * IAM DATA 权限维度桥接（阶段 4，默认关闭）：只配了
     * {@code cairn.iam.data-sources} 且服务客户端密钥非空时创建。
     *
     * <p>创建时立即装到 {@link CairnQueryService} 上：查询前闸门 + 策略包装。
     * 配置台保存策略走 {@code swapPolicy}，包装器会被重新应用。
     */
    @Bean
    public IamDataScopeGate iamDataScopeGate(CairnProperties props,
                                             CairnQueryService queryService) {
        var iam = props.iam();
        if (iam.serviceClientSecret() == null || iam.serviceClientSecret().isBlank()
                || iam.dataSources().isEmpty()) {
            return null;
        }
        var client = new IamDataScopeClient(iam.baseUrl(),
                iam.serviceClientId(), iam.serviceClientSecret());
        var gate = new IamDataScopeGate(client, iam.dataSources());
        queryService.setQueryGate(gate);
        queryService.setPolicyDecorator(gate.decorate());
        log.info("IAM 数据范围桥接已启用：{}", iam.dataSources().keySet());
        return gate;
    }

    /**
     * 权限上报客户端（阶段 3）：只在本配置生效（IAM 开启）且配了服务客户端密钥时创建。
     *
     * <p>密钥缺失返回 {@code null}：本地只跑配置台、不连 IAM 是正常场景，
     * 不该因为「没配上报密钥」让启动日志里多一条告警。
     * {@code CairnPermissionReporter} 用 {@code ObjectProvider} 取它，拿不到就跳过。
     */
    @Bean
    public IamPermissionReporter iamPermissionReporter(CairnProperties props) {
        var iam = props.iam();
        if (iam.serviceClientSecret() == null || iam.serviceClientSecret().isBlank()) {
            return null;
        }
        return new IamPermissionReporter(iam.baseUrl(), iam.appCode(), "Cairn 语义层",
                iam.serviceClientId(), iam.serviceClientSecret());
    }

    @Bean
    public ClientRegistrationRepository clientRegistrationRepository(CairnProperties props) {
        var iam = props.iam();
        ClientRegistration reg = ClientRegistration.withRegistrationId(REGISTRATION_ID)
                .clientId(iam.webClientId())
                .clientSecret(iam.webClientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(iam.redirectUri())
                .scope(List.of())
                .authorizationUri(iam.authorizationUri())
                .tokenUri(iam.tokenUri())
                .userInfoUri(iam.userInfoUri())
                .userInfoAuthenticationMethod(AuthenticationMethod.HEADER)
                .userNameAttributeName("username")
                .clientSettings(ClientSettings.builder().requireProofKey(true).build())
                .build();
        return new InMemoryClientRegistrationRepository(reg);
    }

    /**
     * 回调授权码换令牌后拉取 {@code /iam/principal}：
     * 把 IAM attributes 映射为 {@code ROLE_*}/{@code PERM_*}/{@code SCOPE_*} authorities，
     * 与 Bearer 路径同源。
     */
    @Bean
    public OAuth2UserService<OAuth2UserRequest, OAuth2User> cairnOAuth2UserService() {
        DefaultOAuth2UserService delegate = new DefaultOAuth2UserService();
        return request -> {
            OAuth2User user = delegate.loadUser(request);
            var authorities = IamAuthorities.merge(
                    user.getAuthorities(), user.getAttributes());
            // IAM 的 /iam/principal 响应的用户名属性在顶层 "username"；
            // DefaultOAuth2User 构造器要求该属性存在，缺了就补一个
            var attrs = new java.util.LinkedHashMap<>(user.getAttributes());
            attrs.putIfAbsent("username", user.getName());
            return new DefaultOAuth2User(authorities, attrs, "username");
        };
    }

    @Bean
    public OAuth2AuthorizationRequestResolver authorizationRequestResolver(
            ClientRegistrationRepository repository) {
        var resolver = new DefaultOAuth2AuthorizationRequestResolver(repository,
                "/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return resolver;
    }

    @Bean
    public SecurityFilterChain iamSecurityFilterChain(
            HttpSecurity http,
            CairnProperties props,
            IamIntrospector iamIntrospector,
            ClientRegistrationRepository clientRegistrationRepository,
            OAuth2AuthorizationRequestResolver authorizationRequestResolver,
            OAuth2UserService<OAuth2UserRequest, OAuth2User> cairnOAuth2UserService) throws Exception {

        var entryPoint = new CairnSecurityJson.EntryPoint();
        var deniedHandler = new CairnSecurityJson.Denied();

        // 登录成功：回到 /bff/login?returnTo= 记下的站内深链接；没有就落默认页。
        // defaultSuccessUrl(..., false) 只会跳到固定页，深链接永远回不去。
        var successHandler = new SavedRequestAwareAuthenticationSuccessHandler() {
            @Override
            public void onAuthenticationSuccess(HttpServletRequest request,
                                                HttpServletResponse response,
                                                org.springframework.security.core.Authentication authentication)
                    throws java.io.IOException, jakarta.servlet.ServletException {
                var session = request.getSession(false);
                Object attr = session == null ? null
                        : session.getAttribute(BffController.RETURN_TO_ATTR);
                String target = CairnIamSupport.safeReturnTo(
                        attr == null ? null : String.valueOf(attr));
                if (session != null) {
                    session.removeAttribute(BffController.RETURN_TO_ATTR);
                }
                if (target != null) {
                    clearAuthenticationAttributes(request);
                    response.sendRedirect(request.getContextPath() + target);
                    return;
                }
                super.onAuthenticationSuccess(request, response, authentication);
            }
        };
        successHandler.setDefaultTargetUrl(BffController.DEFAULT_LANDING);

        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName(null);
        CookieCsrfTokenRepository csrfRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepository.setCookiePath("/");

        http
                .authorizeHttpRequests(auth -> auth
                        // 健康检查与静态资源放行（SPA 自身无秘密，数据接口仍要求认证）
                        .requestMatchers("/health", "/actuator/health", "/error").permitAll()
                        .requestMatchers("/console", "/console/**", "/favicon.ico").permitAll()
                        // 登录入口与回调：未登录时也要能走
                        .requestMatchers(LOGIN_URL, CALLBACK_URL, "/oauth2/**").permitAll()
                        .requestMatchers("/bff/me").authenticated()
                        .requestMatchers("/bff/logout").permitAll()
                        .anyRequest().authenticated())
                        .oauth2Login(login -> login
                        .clientRegistrationRepository(clientRegistrationRepository)
                        .authorizedClientRepository(new HttpSessionOAuth2AuthorizedClientRepository())
                        .authorizationEndpoint(a -> a.authorizationRequestResolver(authorizationRequestResolver))
                        .redirectionEndpoint(r -> r.baseUri(CALLBACK_URL))
                        .userInfoEndpoint(u -> u.userService(cairnOAuth2UserService))
                        .successHandler(successHandler)
                        .loginPage(LOGIN_URL))
                .oauth2ResourceServer(rs -> rs
                        .opaqueToken(opaque -> opaque.introspector(iamIntrospector))
                        .authenticationEntryPoint(new CairnSecurityJson.BearerEntryPoint())
                        .accessDeniedHandler(deniedHandler))
                // API 路径用 Cookie XSRF-TOKEN + 头 X-XSRF-TOKEN；Bearer 请求自动豁免
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepository)
                        .csrfTokenRequestHandler(csrfHandler)
                        // MCP HTTP/SSE 由 Bearer/会话认证，客户端不带 CSRF 头
                        .ignoringRequestMatchers("/compile", "/query",
                                "/mcp", "/sse", "/mcp/message"))
                .logout(logout -> logout
                        .logoutUrl("/bff/logout")
                        .logoutRequestMatcher(PathPatternRequestMatcher.pathPattern(
                                HttpMethod.POST, "/bff/logout"))
                        .invalidateHttpSession(true)
                        .deleteCookies(IamSessionConfiguration.COOKIE_NAME, "XSRF-TOKEN")
                        .addLogoutHandler(new com.liusongbo.cairn.web.security.IamLogoutRelay(props.iam().baseUrl()))
                        .logoutSuccessHandler((req, res, auth) -> res.setStatus(204)))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(deniedHandler))
                .addFilterAfter(csrfCookieFilter(), org.springframework.security.web.csrf.CsrfFilter.class)
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable());

        return http.build();
    }

    /**
     * 第一次 GET 就下发 {@code XSRF-TOKEN} Cookie。
     *
     * <p>Spring Security 的 CSRF token 是惰性的：没人读它就不写 Cookie，
     * SPA 的第一次写请求会因读不到 token 而 403。
     */
    static OncePerRequestFilter csrfCookieFilter() {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request,
                                            HttpServletResponse response,
                                            FilterChain filterChain)
                    throws ServletException, IOException {
                Object token = request.getAttribute(CsrfToken.class.getName());
                if (token instanceof CsrfToken csrfToken) {
                    try {
                        csrfToken.getToken();
                    } catch (RuntimeException ignored) {
                        // 读不到 token 不拦请求；写请求仍会被 CsrfFilter 拒绝
                    }
                }
                filterChain.doFilter(request, response);
            }
        };
    }
}
