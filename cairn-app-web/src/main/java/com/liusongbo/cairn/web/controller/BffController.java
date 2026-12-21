package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.web.security.IamPrincipalMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * BFF 端点（阶段 2）：浏览器只认 {@code /bff/me}，令牌不出服务端。
 *
 * <ul>
 *   <li>{@code GET /bff/login}：302 到 Spring Security 授权入口
 *       {@code /oauth2/authorization/iam}（由 Security 配置的 securityMatcher 处理）</li>
 *   <li>{@code GET /bff/me}：已登录返回身份；未登录由 Security 返回 401 JSON</li>
 *   <li>{@code POST /bff/logout}：由 Security 的 LogoutFilter 处理（204）</li>
 *   <li>{@code GET /bff/callback}：由 OAuth2LoginAuthenticationFilter 处理</li>
 * </ul>
 *
 * <p>IAM 关闭时不注册此控制器（{@code /bff/me} 404），前端据此判断 IAM 未启用。
 */
@RestController
@RequestMapping("/bff")
@ConditionalOnProperty(name = "cairn.iam.enabled", havingValue = "true")
public class BffController {

    /** 登录入口：直接跳到 Spring Security 的授权重定向过滤器。 */
    /** 会话里保存登录后回跳地址的属性名；由 {@code CairnIamConfig} 的登录成功处理器读取。 */
    public static final String RETURN_TO_ATTR = "cairn.bff.returnTo";
    /** 默认落地页（没有合法 returnTo 时）。 */
    public static final String DEFAULT_LANDING = "/console/models";

    @GetMapping("/login")
    public ResponseEntity<Void> login(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        // 保留深链接的 returnTo（仅站内路径；拒绝 //host 与反斜杠，防开放重定向）
        String returnTo = CairnIamSupport.safeReturnTo(request.getParameter("returnTo"));
        if (returnTo != null) {
            request.getSession(true).setAttribute(RETURN_TO_ATTR, returnTo);
        }
        response.sendRedirect(request.getContextPath() + "/oauth2/authorization/iam");
        return null;
    }

    /** 当前会话身份。未登录由 Security 拦截为 401 JSON。 */
    @GetMapping(value = "/me", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> me() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("authenticated", false);
            return out;
        }
        var attrs = IamPrincipalMapper.currentAttributes();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("authenticated", true);
        out.put("username", attrs.getOrDefault("username", auth.getName()));
        out.put("displayName", attrs.getOrDefault("displayName", attrs.getOrDefault("username", auth.getName())));
        out.put("userId", attrs.get("userId"));
        out.put("tenant", attrs.get("tenant"));
        out.put("orgId", attrs.get("orgId"));
        out.put("orgCode", attrs.get("orgCode"));
        out.put("orgPath", attrs.get("orgPath"));
        out.put("orgPaths", attrs.get("orgPaths"));
        out.put("orgCodePath", attrs.get("orgCodePath"));
        out.put("orgCodePaths", attrs.get("orgCodePaths"));
        out.put("roles", attrs.get("roles") instanceof List<?> l ? l : List.of());
        out.put("permissions", new java.util.ArrayList<>(IamPrincipalMapper.currentPermissions()));
        out.put("scope", attrs.get("scope") instanceof List<?> l ? l : List.of());
        return out;
    }
}
