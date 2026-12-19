package com.liusongbo.cairn.web.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.web.authentication.logout.LogoutHandler;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 退出登录时顺带注销 IAM 的 SSO 会话。
 *
 * <h2>为什么服务端代转</h2>
 *
 * <p>IAM 的 {@code POST /iam/auth/logout} 是浏览器会话接口：要 {@code IAM_SESSION}
 * Cookie 与 {@code IAM-XSRF-TOKEN} CSRF 头。Cairn 控制台与 IAM 同主机不同端口部署时
 * 浏览器会把两个 Cookie 一并带到 Cairn 的 {@code /bff/logout} 请求上，由服务端代转
 * 一次调用即可删掉 IAM Redis 里的会话 —— 否则用户回到登录页会被 IAM 静默重新登录，
 * 看起来「退不出去」。
 *
 * <p>失败只记日志、不阻断本地登出（IAM 不可达时本地会话仍会被清除）。
 * 不记录 Cookie/令牌内容。
 */
public final class IamLogoutRelay implements LogoutHandler {

    private static final Logger log = LoggerFactory.getLogger(IamLogoutRelay.class);

    public static final String IAM_SESSION_COOKIE = "IAM_SESSION";
    public static final String IAM_XSRF_COOKIE = "IAM-XSRF-TOKEN";

    private final String iamBaseUrl;

    public IamLogoutRelay(String iamBaseUrl) {
        this.iamBaseUrl = iamBaseUrl;
    }

    @Override
    public void logout(HttpServletRequest request,
                       jakarta.servlet.http.HttpServletResponse response,
                       org.springframework.security.core.Authentication authentication) {
        if (iamBaseUrl == null || iamBaseUrl.isBlank()) {
            return;
        }
        String iamSession = stripQuotes(cookieValue(request, IAM_SESSION_COOKIE));
        String iamXsrf = stripQuotes(cookieValue(request, IAM_XSRF_COOKIE));
        if (iamSession == null || iamXsrf == null) {
            log.info("跳过 IAM 会话注销：请求未携带 IAM 会话 Cookie（仅单点访问 Cairn 时常见）");
            return;
        }
        try {
            var client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2)).build();
            // 浏览器同主机持有 IAM 会话 Cookie，带上 Cookie + CSRF 头代转一次登出
            var req = HttpRequest.newBuilder(URI.create(iamBaseUrl + "/iam/auth/logout"))
                    .timeout(Duration.ofSeconds(2))
                    .header("Cookie", IAM_SESSION_COOKIE + "=" + iamSession
                            + "; " + IAM_XSRF_COOKIE + "=" + iamXsrf)
                    .header("X-XSRF-TOKEN", iamXsrf)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            int status = client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 400) {
                log.warn("IAM 会话注销返回 {}", status);
            }
        } catch (Exception e) {
            log.warn("IAM 会话注销失败（本地会话仍会被清除）：{}", e.getMessage());
        }
    }

    /**
     * Servlet 容器的 Cookie 值可能带引号（RFC 6265 允许），而 IAM 的 CSRF 校验比的是原始
     * token 值，不能带引号。空值返回 null。
     */
    static String stripQuotes(String v) {
        if (v == null) {
            return null;
        }
        String s = v.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        return s.isBlank() ? null : s;
    }

    private static String cookieValue(HttpServletRequest request, String name) {
        if (request == null || request.getCookies() == null) {
            return null;
        }
        for (var c : request.getCookies()) {
            if (name.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                return c.getValue();
            }
        }
        return null;
    }
}
