package com.liusongbo.cairn.web;

import com.liusongboyy.iam.client.IamIntrospector;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 浏览器 BFF 登录全流程：/bff/login → 假 IAM 授权 → /bff/callback →
 * 会话 Cookie → /bff/me → 带 CSRF 的写请求 → POST /bff/logout。
 *
 * <p>用一个 JDK 内置的假 IAM（授权端点/令牌端点/用户信息端点）驱动完整的
 * oauth2Login 流程；不依赖真实 IAM、Redis 或外部网络。
 */
@DisplayName("IAM 浏览器登录（BFF + PKCE）")
class IamLoginFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer fakeIam;
    private FakeIam fake;
    private CairnApplication.Running server;
    private HttpClient http;
    private String authenticatorBase;

    /** 假 IAM：授权端点直接把 code 回调到 redirect_uri；令牌端点返回不透明令牌。 */
    private static final class FakeIam {
        final AtomicReference<String> lastAuthorizeQuery = new AtomicReference<>();
        final AtomicReference<String> lastTokenBody = new AtomicReference<>();
        final AtomicReference<String> lastUserInfoAuth = new AtomicReference<>();
        final AtomicReference<String> lastLogoutCookie = new AtomicReference<>();
        final AtomicReference<String> lastLogoutXsrf = new AtomicReference<>();
        String issuerBase;

        void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/oauth2/authorize")) {
                String query = ex.getRequestURI().getRawQuery();
                lastAuthorizeQuery.set(query);
                Map<String, String> params = parseQuery(query);
                String redirect = params.get("redirect_uri");
                String state = params.get("state");
                String location = redirect + "?code=test-code&state="
                        + java.net.URLEncoder.encode(state == null ? "" : state, StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Location", location);
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            if (path.equals("/oauth2/token")) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                lastTokenBody.set(body);
                String json = """
                        {"access_token":"iam-access-token","token_type":"Bearer","expires_in":1800}
                        """;
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, json.getBytes(StandardCharsets.UTF_8).length);
                ex.getResponseBody().write(json.getBytes(StandardCharsets.UTF_8));
                ex.close();
                return;
            }
            if (path.equals("/iam/auth/logout")) {
                lastLogoutCookie.set(ex.getRequestHeaders().getFirst("Cookie"));
                lastLogoutXsrf.set(ex.getRequestHeaders().getFirst("X-XSRF-TOKEN"));
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            if (path.equals("/iam/principal")) {
                lastUserInfoAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
                String json = """
                        {"userId":42,"tenant":"t_default","username":"alice","displayName":"Alice",
                         "orgId":7,"orgCode":"east","orgPath":"/1/7","orgPaths":["/1/7"],
                         "orgCodePath":"/HQ/east","orgCodePaths":["/HQ/east"],
                         "roles":["analyst","zone_manager"],
                         "permissions":["cairn.page.models","cairn.action.model.edit","cairn.action.policy.edit"],
                         "scope":[],"clientId":"cairn-app","tokenVersion":1}
                        """;
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, json.getBytes(StandardCharsets.UTF_8).length);
                ex.getResponseBody().write(json.getBytes(StandardCharsets.UTF_8));
                ex.close();
                return;
            }
            ex.sendResponseHeaders(404, -1);
            ex.close();
        }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        if (query == null) return out;
        for (String pair : query.split("&")) {
            int i = pair.indexOf('=');
            if (i < 0) continue;
            out.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static final class NoopIntrospector extends IamIntrospector {
        NoopIntrospector() {
            super("http://127.0.0.1:1", null, java.time.Duration.ofSeconds(1));
        }
        @Override
        public OAuth2AuthenticatedPrincipal introspect(String token) {
            throw new BadOpaqueTokenException("无效");
        }
    }

    @BeforeEach
    void start() throws Exception {
        fake = new FakeIam();
        fakeIam = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeIam.createContext("/", ex -> {
            try {
                fake.handle(ex);
            } catch (Exception e) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
            }
        });
        fakeIam.start();
        int iamPort = fakeIam.getAddress().getPort();
        fake.issuerBase = "http://127.0.0.1:" + iamPort;

        // 先选空闲端口给 Cairn（redirect-uri 需与 IAM 登记一致）
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:loginflow" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");

        // Cairn 需要知道自己的端口才能生成 redirect_uri：先固定一个空闲端口
        int cairnPort;
        try (var ss = new java.net.ServerSocket(0)) {
            cairnPort = ss.getLocalPort();
        }
        System.setProperty("cairn.iam.base-url", fake.issuerBase);
        System.setProperty("cairn.iam.web-client-id", "cairn-app");
        System.setProperty("cairn.iam.web-client-secret", "s3cret");
        System.setProperty("cairn.iam.redirect-uri",
                "http://127.0.0.1:" + cairnPort + "/bff/callback");
        System.setProperty("cairn.iam.session-store", "memory");
        try {
            server = CairnApplication.start(
                    CairnApplication.Config.ofDataSource(h2, cairnPort)
                            .iamEnabled(true)
                            .introspector(new NoopIntrospector()));
        } finally {
            System.clearProperty("cairn.iam.base-url");
            System.clearProperty("cairn.iam.web-client-id");
            System.clearProperty("cairn.iam.web-client-secret");
            System.clearProperty("cairn.iam.redirect-uri");
            System.clearProperty("cairn.iam.session-store");
        }
        authenticatorBase = "http://127.0.0.1:" + server.port();
        http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .cookieHandler(new java.net.CookieManager())
                .build();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
        if (fakeIam != null) {
            fakeIam.stop(0);
        }
    }

    @Test
    @DisplayName("完整登录流程：授权跳转带 PKCE → 回调建会话 → /bff/me 返回身份 → 写请求校验 CSRF → 登出清会话")
    void fullBffFlow() throws Exception {
        // 1. /bff/login → 302 /oauth2/authorization/iam
        var r1 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/bff/login"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r1.statusCode()).isIn(302, 303, 307);
        String authz = r1.headers().firstValue("Location").orElse("");
        assertThat(authz).contains("/oauth2/authorization/iam");

        // 2. 授权重定向过滤器 → 302 到 IAM /oauth2/authorize（带 code_challenge）
        var r2 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/oauth2/authorization/iam"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r2.statusCode()).isIn(302, 303, 307);
        String authorizeUrl = r2.headers().firstValue("Location").orElse("");
        assertThat(authorizeUrl).contains("/oauth2/authorize")
                .contains("code_challenge=").contains("code_challenge_method=S256")
                .contains("client_id=cairn-app");

        // 3. 假 IAM 授权 → 302 回 /bff/callback?code=...&state=...
        var r3 = http.send(HttpRequest.newBuilder(URI.create(authorizeUrl))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r3.statusCode()).isIn(302, 303, 307);
        String callbackUrl = r3.headers().firstValue("Location").orElse("");
        assertThat(callbackUrl).contains("/bff/callback")
                .contains("code=test-code").contains("state=");

        // 4. 回调：换令牌 → 拉 /iam/principal → 建立会话
        var r4 = http.send(HttpRequest.newBuilder(URI.create(callbackUrl))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r4.statusCode()).as("body=" + r4.body()).isIn(302, 303);
        assertThat(r4.headers().firstValue("Location").orElse("")).endsWith("/console/models");
        String sessionCookie = r4.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("CAIRN_SESSION=")).findFirst().orElse("");
        assertThat(sessionCookie).as("Set-Cookie: " + r4.headers().allValues("Set-Cookie"))
                .contains("CAIRN_SESSION=");
        assertThat(sessionCookie.toLowerCase()).contains("httponly");
        assertThat(sessionCookie).containsIgnoringCase("SameSite=Lax");

        // 5. /bff/me 已登录：返回身份、角色、权限
        var r5 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/bff/me"))
                .header("Accept", "application/json").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r5.statusCode()).as("body=" + r5.body()).isEqualTo(200);
        JsonNode me = JSON.readTree(r5.body());
        assertThat(me.get("authenticated").asBoolean()).isTrue();
        assertThat(me.get("username").asText()).isEqualTo("alice");
        assertThat(me.get("displayName").asText()).isEqualTo("Alice");
        assertThat(me.get("roles").toString()).contains("analyst", "zone_manager");
        assertThat(me.get("permissions").toString()).contains("cairn.page.models",
                "cairn.action.model.edit", "cairn.action.policy.edit");
        assertThat(me.get("orgCodePath").asText()).isEqualTo("/HQ/east");

        // 6. 会话访问 /api/v1/models 需要 CSRF（先 GET 拿 XSRF-TOKEN）
        var r6 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/api/v1/models"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r6.statusCode()).as("body=" + r6.body()).isEqualTo(200);
        var cookieManager = (java.net.CookieManager) http.cookieHandler().orElseThrow();
        String xsrf = cookieManager.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("XSRF-TOKEN"))
                .map(java.net.HttpCookie::getValue).findFirst().orElse("");
        assertThat(xsrf).as("XSRF-TOKEN cookie").isNotBlank();

        // 无 CSRF 头的 POST → 403 csrf
        var r7 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/api/v1/models"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"x\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r7.statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(r7.body()).get("code").asText()).isEqualTo("csrf");

        // 带 X-XSRF-TOKEN 的 POST → 通过 CSRF，进入业务（缺 name → 201 或校验通过；这里仅验证不是 403/401）
        var r8 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/api/v1/models"))
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", xsrf)
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"x\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r8.statusCode()).as("body=" + r8.body()).isNotIn(401, 403);

        // 7. 登出：POST /bff/logout 带 CSRF → 204；会话失效
        var r9 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/bff/logout"))
                .header("X-XSRF-TOKEN", xsrf)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r9.statusCode()).as("body=" + r9.body()).isEqualTo(204);

        var r10 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/bff/me"))
                .header("Accept", "application/json").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r10.statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("深链接回跳：/bff/login?returnTo=/console/policy 登录后回到 /console/policy")
    void returnToDeepLinkAfterLogin() throws Exception {
        var r1 = http.send(HttpRequest.newBuilder(URI.create(
                        authenticatorBase + "/bff/login?returnTo=/console/policy"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r1.statusCode()).isIn(302, 303, 307);

        var r2 = http.send(HttpRequest.newBuilder(URI.create(
                        authenticatorBase + "/oauth2/authorization/iam"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        String authorizeUrl = r2.headers().firstValue("Location").orElse("");
        var r3 = http.send(HttpRequest.newBuilder(URI.create(authorizeUrl))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        String callbackUrl = r3.headers().firstValue("Location").orElse("");
        var r4 = http.send(HttpRequest.newBuilder(URI.create(callbackUrl))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r4.statusCode()).as("body=" + r4.body()).isIn(302, 303);
        assertThat(r4.headers().firstValue("Location").orElse("")).endsWith("/console/policy");
    }

    @Test
    @DisplayName("深链接回跳：非站内 returnTo（//evil.com、/\\evil）被忽略，落默认页")
    void unsafeReturnToIgnored() throws Exception {
        for (String bad : List.of("//evil.com/x", "/console/\\evil.com", "/policy", "/api/v1/models")) {
            var c = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .cookieHandler(new java.net.CookieManager())
                    .build();
            var r1 = c.send(HttpRequest.newBuilder(URI.create(authenticatorBase
                            + "/bff/login?returnTo=" + java.net.URLEncoder.encode(bad, StandardCharsets.UTF_8)))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r1.statusCode()).isIn(302, 303, 307);
            var r2 = c.send(HttpRequest.newBuilder(URI.create(
                            authenticatorBase + "/oauth2/authorization/iam"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            String authorizeUrl = r2.headers().firstValue("Location").orElse("");
            var r3 = c.send(HttpRequest.newBuilder(URI.create(authorizeUrl))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            String callbackUrl = r3.headers().firstValue("Location").orElse("");
            var r4 = c.send(HttpRequest.newBuilder(URI.create(callbackUrl))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r4.headers().firstValue("Location").orElse(""))
                    .as("bad returnTo=" + bad)
                    .endsWith("/console/models");
        }
    }

    @Test
    @DisplayName("登出同时注销 IAM SSO 会话：带 IAM_SESSION + IAM-XSRF-TOKEN 时服务端代转 POST /iam/auth/logout")
    void logoutRelaysIamSsoLogout() throws Exception {
        // 先完成登录拿到 Cairn 会话
        var r1 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/bff/login"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        var r2 = http.send(HttpRequest.newBuilder(URI.create(
                        authenticatorBase + "/oauth2/authorization/iam"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        var r3 = http.send(HttpRequest.newBuilder(URI.create(
                        r2.headers().firstValue("Location").orElse("")))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        var r4 = http.send(HttpRequest.newBuilder(URI.create(
                        r3.headers().firstValue("Location").orElse("")))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r4.statusCode()).isIn(302, 303);

        // 浏览器同时持有 IAM 会话 Cookie（同主机部署时随 /bff/logout 一起带上）
        var store = ((java.net.CookieManager) http.cookieHandler().orElseThrow()).getCookieStore();
        var iamSession = new java.net.HttpCookie("IAM_SESSION", "iam-session-value");
        iamSession.setPath("/");
        iamSession.setDomain("127.0.0.1");
        var iamXsrf = new java.net.HttpCookie("IAM-XSRF-TOKEN", "iam-xsrf-value");
        iamXsrf.setPath("/");
        iamXsrf.setDomain("127.0.0.1");
        store.add(URI.create(authenticatorBase), iamSession);
        store.add(URI.create(authenticatorBase), iamXsrf);

        var r5 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/api/v1/models"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r5.statusCode()).isEqualTo(200);
        String xsrf = store.getCookies().stream()
                .filter(c -> c.getName().equals("XSRF-TOKEN"))
                .map(java.net.HttpCookie::getValue).findFirst().orElse("");
        assertThat(xsrf).isNotBlank();

        var r6 = http.send(HttpRequest.newBuilder(URI.create(authenticatorBase + "/bff/logout"))
                .header("X-XSRF-TOKEN", xsrf)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r6.statusCode()).isEqualTo(204);
        assertThat(fake.lastLogoutXsrf.get()).as("X-XSRF-TOKEN 头").isEqualTo("iam-xsrf-value");
        assertThat(fake.lastLogoutCookie.get()).as("Cookie")
                .contains("IAM_SESSION=iam-session-value")
                .contains("IAM-XSRF-TOKEN=iam-xsrf-value");
    }
}
