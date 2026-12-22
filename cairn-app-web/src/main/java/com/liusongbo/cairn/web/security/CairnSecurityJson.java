package com.liusongbo.cairn.web.security;

import com.liusongbo.cairn.web.http.Result;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 安全层的 JSON 错误输出：401 / 403 都是统一的 {@link Result} 封套。
 *
 * <h2>为什么 API 路径不能 302</h2>
 *
 * <p>浏览器 fetch 会自动跟随 302 到 IAM 登录页，前端只拿到 200 的 HTML ——
 * 解析失败后看不出真实原因是「未登录」。所以 API 路径一律 401 JSON；
 * 只有页面导航（{@code /console/**} 等）才 302 到 {@code /bff/login}。
 *
 * <h2>IAM 不可用 ≠ 令牌无效</h2>
 *
 * <p>{@code IamIntrospector} 在内省连不上 IAM 时抛
 * {@code OAuth2AuthenticationException("introspection_unavailable")}。
 * 这里把它映射为 503 {@code iam_unavailable}（仍是拒绝，不是放行），
 * 让调用方能区分「令牌无效」与「权限服务暂不可用」。
 */
public final class CairnSecurityJson {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private CairnSecurityJson() {
    }

    /** 写一个 JSON 错误封套。 */
    public static void write(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(JSON.writeValueAsString(Result.error(code, message)));
    }

    /** 未认证：API 路径 401 JSON，页面导航 302 到 /bff/login。 */
    public static final class EntryPoint implements AuthenticationEntryPoint {

        private final LoginUrlAuthenticationEntryPoint loginRedirect =
                new LoginUrlAuthenticationEntryPoint("/bff/login");

        @Override
        public void commence(HttpServletRequest request, HttpServletResponse response,
                             AuthenticationException authException) throws IOException, jakarta.servlet.ServletException {
            if (isApiRequest(request)) {
                if (isIamUnavailable(authException)) {
                    write(response, 503, "iam_unavailable", "权限服务暂不可用");
                } else {
                    write(response, 401, "unauthenticated", "未登录或会话已失效");
                }
                return;
            }
            loginRedirect.commence(request, response, authException);
        }
    }

    /** 已认证但无权限（含 CSRF 校验失败）：403 JSON。 */
    public static final class Denied implements AccessDeniedHandler {

        @Override
        public void handle(HttpServletRequest request, HttpServletResponse response,
                           AccessDeniedException accessDeniedException) throws IOException {
            boolean csrf = accessDeniedException instanceof
                    org.springframework.security.web.csrf.CsrfException;
            if (csrf) {
                write(response, 403, "csrf", "CSRF 校验失败，请刷新页面后重试");
            } else {
                write(response, 403, "forbidden", "没有权限执行此操作");
            }
        }
    }

    /** Bearer 过滤器专用入口：始终 JSON（不管路径是不是页面）。 */
    public static final class BearerEntryPoint implements AuthenticationEntryPoint {
        @Override
        public void commence(HttpServletRequest request, HttpServletResponse response,
                             AuthenticationException authException) throws IOException, jakarta.servlet.ServletException {
            if (isIamUnavailable(authException)) {
                write(response, 503, "iam_unavailable", "权限服务暂不可用");
            } else {
                write(response, 401, "unauthenticated", "令牌无效或已过期");
            }
        }
    }

    /** API / XHR 请求判定：这些路径返回 JSON，不重定向。 */
    public static boolean isApiRequest(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            path = "";
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        if (path.startsWith("/api/")
                || path.equals("/bff/me")
                || path.startsWith("/bff/me/")
                || path.equals("/compile")
                || path.equals("/query")
                || path.equals("/models")
                || path.equals("/mcp")
                || path.equals("/mcp/message")
                || path.equals("/sse")
                || path.equals("/bff/logout")) {
            return true;
        }
        String accept = request.getHeader("Accept");
        String xrw = request.getHeader("X-Requested-With");
        return (accept != null && accept.contains("application/json"))
                || "XMLHttpRequest".equalsIgnoreCase(xrw);
    }

    public static boolean isIamUnavailable(AuthenticationException e) {
        Throwable t = e;
        for (int i = 0; i < 8 && t != null; i++) {
            if (t instanceof OAuth2AuthenticationException oauth) {
                if ("introspection_unavailable".equals(oauth.getError().getErrorCode())) {
                    return true;
                }
            }
            if (t instanceof org.springframework.security.authentication.AuthenticationServiceException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }
}
