package com.liusongbo.cairn.web.security;

import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.http.RequestValidationException;
import com.liusongbo.cairn.web.service.IamDirectoryService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IAM 目录服务（阶段 4）：角色目录缓存、用户搜索、
 * 未启用/凭据缺失返回 enabled=false、IAM 失败返回 503。
 */
@DisplayName("IAM 目录服务")
class IamDirectoryServiceTest {

    private HttpServer fakeIam;
    private final AtomicReference<String> lastRolesAuth = new AtomicReference<>();
    private final AtomicReference<String> lastUsersQuery = new AtomicReference<>();
    private final AtomicInteger rolesCalls = new AtomicInteger();
    private volatile int rolesStatus = 200;
    private volatile int usersStatus = 200;

    @BeforeEach
    void startFakeIam() throws IOException {
        fakeIam = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeIam.createContext("/oauth2/token", ex -> {
            byte[] json = "{\"access_token\":\"svc-token\",\"token_type\":\"Bearer\",\"expires_in\":300}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        fakeIam.createContext("/iam/policy/roles", ex -> {
            rolesCalls.incrementAndGet();
            lastRolesAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            if (rolesStatus != 200) {
                ex.sendResponseHeaders(rolesStatus, -1);
                ex.close();
                return;
            }
            byte[] json = """
                    {"items":[
                      {"code":"super_admin","name":"超级管理员","category":"ADMIN","enabled":true},
                      {"code":"分析师","name":"分析师","category":"DATA","enabled":true},
                      {"code":"old_role","name":"旧角色","category":"FUNCTION","enabled":false}
                    ]}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        fakeIam.createContext("/iam/policy/users", ex -> {
            lastUsersQuery.set(ex.getRequestURI().getRawQuery());
            if (usersStatus != 200) {
                ex.sendResponseHeaders(usersStatus, -1);
                ex.close();
                return;
            }
            byte[] json = """
                    {"items":[{"username":"alice","displayName":"Alice","status":"ACTIVE"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        fakeIam.start();
    }

    @AfterEach
    void stopFakeIam() {
        if (fakeIam != null) {
            fakeIam.stop(0);
        }
    }

    private CairnProperties props(boolean enabled, String secret, Map<String, String> dataSources) {
        var iam = new CairnProperties.Iam(true, "http://127.0.0.1:" + fakeIam.getAddress().getPort(),
                "cairn", "cairn-resource-server", secret, "cairn-app", "",
                "http://127.0.0.1:18090/bff/callback", 30, "memory", dataSources);
        if (!enabled) {
            iam = new CairnProperties.Iam(false, iam.baseUrl(), "cairn", "", "", "cairn-app", "",
                    iam.redirectUri(), 30, "memory", dataSources);
        }
        return new CairnProperties(null, null, null, null, null, iam, null, null);
    }

    @Test
    @DisplayName("IAM 关闭：enabled=false，角色/用户为空列表（不报错）")
    void iamDisabledReturnsFlag() {
        var svc = new IamDirectoryService(props(false, "", Map.of()));
        assertThat(svc.enabled()).isFalse();
        var roles = svc.roles();
        assertThat(roles.get("enabled")).isEqualTo(false);
        assertThat((java.util.List<?>) roles.get("roles")).isEmpty();
        var users = svc.users("a", 10);
        assertThat(users.get("enabled")).isEqualTo(false);
        assertThat((java.util.List<?>) users.get("users")).isEmpty();
    }

    @Test
    @DisplayName("IAM 开启但缺服务客户端密钥：同样 enabled=false，不尝试调 IAM")
    void missingSecretReturnsFlag() {
        var svc = new IamDirectoryService(props(true, "", Map.of()));
        assertThat(svc.enabled()).isFalse();
        assertThat(svc.roles().get("enabled")).isEqualTo(false);
        assertThat(rolesCalls.get()).isZero();
    }

    @Test
    @DisplayName("角色目录：映射字段 + 短 TTL 缓存（第二次不重复请求 IAM）")
    void rolesCached() {
        var svc = new IamDirectoryService(props(true, "secret", Map.of()));
        var first = svc.roles();
        var second = svc.roles();

        assertThat(first.get("enabled")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        var roles = (java.util.List<Map<String, Object>>) first.get("roles");
        assertThat(roles).hasSize(3);
        assertThat(roles.get(0)).containsEntry("code", "super_admin")
                .containsEntry("name", "超级管理员").containsEntry("category", "ADMIN")
                .containsEntry("enabled", true);
        assertThat(roles.get(2)).containsEntry("enabled", false);
        assertThat(rolesCalls.get()).as("第二次应命中缓存").isEqualTo(1);
        assertThat(lastRolesAuth.get()).isEqualTo("Bearer svc-token");
        assertThat(second.get("roles")).isEqualTo(first.get("roles"));

        svc.clearCache();
        svc.roles();
        assertThat(rolesCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("角色目录 IAM 失败 → 503 iam_unavailable（不返回空列表冒充没有角色）")
    void rolesFailureIs503() {
        rolesStatus = 500;
        var svc = new IamDirectoryService(props(true, "secret", Map.of()));

        assertThatThrownBy(svc::roles)
                .isInstanceOf(RequestValidationException.class)
                .satisfies(e -> {
                    var rve = (RequestValidationException) e;
                    assertThat(rve.status()).isEqualTo(503);
                    assertThat(rve.code()).isEqualTo("iam_unavailable");
                });
    }

    @Test
    @DisplayName("用户搜索：keyword/limit 透传，limit 夹到 [1, 50]")
    void usersSearch() {
        var svc = new IamDirectoryService(props(true, "secret", Map.of()));

        var out = svc.users(" alice ", 10);
        assertThat(out.get("enabled")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        var users = (java.util.List<Map<String, Object>>) out.get("users");
        assertThat(users).hasSize(1);
        assertThat(users.get(0)).containsEntry("username", "alice")
                .containsEntry("displayName", "Alice").containsEntry("status", "ACTIVE");
        assertThat(lastUsersQuery.get()).contains("keyword=alice").contains("limit=10");

        svc.users(null, 999);
        assertThat(lastUsersQuery.get()).contains("limit=50");
        svc.users(null, 0);
        assertThat(lastUsersQuery.get()).contains("limit=1");
    }

    @Test
    @DisplayName("用户目录 IAM 失败 → 503 iam_unavailable")
    void usersFailureIs503() {
        usersStatus = 403;
        var svc = new IamDirectoryService(props(true, "secret", Map.of()));

        assertThatThrownBy(() -> svc.users("x", 5))
                .isInstanceOf(RequestValidationException.class)
                .satisfies(e -> assertThat(((RequestValidationException) e).status()).isEqualTo(503));
    }
}
