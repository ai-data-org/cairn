package com.liusongbo.cairn.web.security;

import com.liusongboyy.iam.client.IamPermissionReporter;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 权限上报（阶段 3）：启动时把 {@link CairnPermissions} 的清单与导航推给 IAM。
 *
 * <p>用 JDK 内置 {@link HttpServer} 做假 IAM：令牌端点 + 上报端点。
 * 验证上报体、鉴权头与「失败不拦启动」。
 */
@DisplayName("Cairn 权限上报")
class CairnPermissionReporterTest {

    private HttpServer fakeIam;
    private final AtomicReference<String> tokenScope = new AtomicReference<>();
    private final AtomicReference<String> reportAuth = new AtomicReference<>();
    private final AtomicReference<String> reportPath = new AtomicReference<>();
    private final AtomicReference<String> reportBody = new AtomicReference<>();
    private volatile int reportStatus = 200;
    private volatile String reportResponse = "{\"code\":0,\"message\":\"ok\",\"data\":{\"pendingAdded\":3,\"updated\":1,\"unchanged\":0}}";

    @BeforeEach
    void startFakeIam() throws IOException {
        fakeIam = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeIam.createContext("/oauth2/token", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            tokenScope.set(body);
            byte[] json = "{\"access_token\":\"svc-token\",\"token_type\":\"Bearer\",\"expires_in\":300}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        fakeIam.createContext("/iam/permissions/", ex -> {
            reportPath.set(ex.getRequestURI().getPath());
            reportAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            reportBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] json = reportResponse.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(reportStatus, json.length);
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

    private String baseUrl() {
        return "http://127.0.0.1:" + fakeIam.getAddress().getPort();
    }

    private static ObjectProvider<IamPermissionReporter> provider(IamPermissionReporter client) {
        return new ObjectProvider<>() {
            @Override
            public IamPermissionReporter getObject() {
                if (client == null) {
                    throw new NoSuchBeanDefinitionException(IamPermissionReporter.class);
                }
                return client;
            }

            @Override
            public IamPermissionReporter getObject(Object... args) {
                return getObject();
            }

            @Override
            public IamPermissionReporter getIfAvailable() {
                return client;
            }

            @Override
            public IamPermissionReporter getIfUnique() {
                return client;
            }

            @Override
            public Iterator<IamPermissionReporter> iterator() {
                return client == null
                        ? java.util.Collections.emptyIterator()
                        : java.util.Collections.singleton(client).iterator();
            }
        };
    }

    @Test
    @DisplayName("上报全量权限码与导航，appCode 在路径里，scope 是 iam.permission.report")
    void reportsCatalogAndNav() {
        IamPermissionReporter client = new IamPermissionReporter(
                baseUrl(), "cairn", "Cairn 语义层", "cairn-resource-server", "secret");
        new CairnPermissionReporter(provider(client), "0.1.0").run(null);

        assertThat(tokenScope.get()).contains("grant_type=client_credentials")
                .contains("scope=iam.permission.report");
        assertThat(reportPath.get()).isEqualTo("/iam/permissions/cairn/report");
        assertThat(reportAuth.get()).isEqualTo("Bearer svc-token");

        String body = reportBody.get();
        assertThat(body).contains("\"appVersion\":\"0.1.0\"");
        for (var item : CairnPermissions.ALL) {
            assertThat(body).as("上报缺少权限码 %s", item.code()).contains("\"code\":\"" + item.code() + "\"");
        }
        assertThat(body).contains("\"nav\"");
        assertThat(body).contains("\"label\":\"Cairn 语义层\"");
        assertThat(body).contains("\"path\":\"/console/models\"");
        assertThat(body).contains("\"path\":\"/console/datasources\"");
    }

    @Test
    @DisplayName("全部是已知码（pendingAdded=0）时正常完成")
    void allKnownCodes() {
        reportResponse = "{\"code\":0,\"message\":\"ok\",\"data\":{\"pendingAdded\":0,\"updated\":2,\"unchanged\":18}}";
        IamPermissionReporter client = new IamPermissionReporter(
                baseUrl(), "cairn", "cairn-resource-server", "secret");
        assertThatCode(() -> new CairnPermissionReporter(provider(client), "unknown").run(null))
                .doesNotThrowAnyException();
        assertThat(reportBody.get()).contains("\"code\":\"cairn.page.models\"");
    }

    @Test
    @DisplayName("未配置上报客户端（无密钥/IAM 关闭）：跳过，不报错")
    void skipsWhenNoClient() {
        assertThatCode(() -> new CairnPermissionReporter(provider(null), "unknown").run(null))
                .doesNotThrowAnyException();
        assertThat(reportPath.get()).isNull();
    }

    @Test
    @DisplayName("IAM 不可用/拒绝：只告警不抛异常，绝不拦启动")
    void failureNeverBlocksStartup() {
        fakeIam.stop(0);
        IamPermissionReporter client = new IamPermissionReporter(
                baseUrl(), "cairn", "cairn-resource-server", "secret");
        assertThatCode(() -> new CairnPermissionReporter(provider(client), "unknown").run(null))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("IAM 拒绝上报（HTTP 400）：只告警不抛异常")
    void rejectedReportDoesNotThrow() {
        reportStatus = 400;
        reportResponse = "{\"code\":\"bad_request\",\"message\":\"前缀不对\"}";
        IamPermissionReporter client = new IamPermissionReporter(
                baseUrl(), "cairn", "cairn-resource-server", "secret");
        assertThatCode(() -> new CairnPermissionReporter(provider(client), "unknown").run(null))
                .doesNotThrowAnyException();
        assertThat(reportBody.get()).contains("\"permissions\":[");
    }

    @Test
    @DisplayName("清单包含与 App.vue 导航对应的 8 个页面码，且都是 PAGE 类型")
    void navPagesArePageKind() {
        List<String> navCodes = CairnPermissions.NAV.stream()
                .map(CairnPermissions.NavEntry::permission).toList();
        assertThat(navCodes).containsExactlyInAnyOrderElementsOf(CairnPermissions.allPageCodes());
    }
}
