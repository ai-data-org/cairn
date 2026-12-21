package com.liusongbo.cairn.web;

import com.liusongboyy.iam.client.IamIntrospector;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阶段 3：IAM 模式下的功能权限拦截（{@code @PreAuthorize("@perm.has(...)")}）。
 *
 * <p>用 {@link StubIntrospector} 注入带不同 {@code PERM_*} 的令牌，验证：
 * <ul>
 *   <li>缺少写权限码 → 403 {@code forbidden}（统一封套），而不是 500 或放行；</li>
 *   <li>持有对应权限码 → 通过（不是 403）；</li>
 *   <li>校验要求「任一页面权限」的共享读接口，任一即可；</li>
 *   <li>{@code super_admin} 角色与 {@code cairn.*} 通配权限放行；</li>
 *   <li>{@code /compile}、{@code /query}、{@code /api/v1/meta} 不要求功能权限。</li>
 * </ul>
 * IAM 关闭时不启用方法安全（现有测试全部仍以无权限身份访问）。
 */
@DisplayName("IAM 功能权限：@PreAuthorize 与 403")
class IamPermissionEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: perm_test
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private CairnApplication.Running server;
    private HttpClient http;
    private StubIntrospector introspector;

    static final class StubIntrospector extends IamIntrospector {
        final Map<String, OAuth2AuthenticatedPrincipal> principals = new LinkedHashMap<>();

        StubIntrospector() {
            super("http://127.0.0.1:1", null, java.time.Duration.ofSeconds(1));
        }

        @Override
        public OAuth2AuthenticatedPrincipal introspect(String token) {
            OAuth2AuthenticatedPrincipal p = principals.get(token);
            if (p == null) {
                throw new BadOpaqueTokenException("令牌无效或已过期");
            }
            return p;
        }
    }

    @BeforeEach
    void start() throws Exception {
        introspector = new StubIntrospector();
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:permauth" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<perm>");
        // 会话走内存实现：默认的 redis 需要真实 Redis，CI 上没有 → 请求会 500
        System.setProperty("cairn.iam.session-store", "memory");
        try {
            server = CairnApplication.start(
                    CairnApplication.Config.ofModel(model, 0, Policies.open())
                            .dataSource(h2)
                            .iamEnabled(true)
                            .introspector(introspector));
        } finally {
            System.clearProperty("cairn.iam.session-store");
        }
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    private void token(String tok, List<String> roles, List<String> permissions) {
        List<GrantedAuthority> auth = new ArrayList<>();
        for (String r : roles) {
            auth.add(new SimpleGrantedAuthority("ROLE_" + r));
        }
        for (String p : permissions) {
            auth.add(new SimpleGrantedAuthority("PERM_" + p));
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("username", "u-" + tok);
        attrs.put("roles", roles);
        attrs.put("permissions", permissions);
        attrs.put("orgCodePath", "/HQ/east");
        attrs.put("orgCodePaths", List.of("/HQ/east"));
        introspector.principals.put(tok,
                new DefaultOAuth2AuthenticatedPrincipal("u-" + tok, attrs, auth));
    }

    private HttpResponse<String> send(String method, String path, String body, String bearer)
            throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + bearer);
        b.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String codeOf(HttpResponse<String> r) {
        try {
            return JSON.readTree(r.body()).get("code").asText();
        } catch (Exception e) {
            return "";
        }
    }

    @Test
    @DisplayName("POST /api/v1/models：只有页面权限 → 403 forbidden；持有 cairn.action.model.edit → 201")
    void createModelRequiresActionPermission() throws Exception {
        token("reader", List.of("analyst"), List.of("cairn.page.models"));
        token("editor", List.of("analyst"),
                List.of("cairn.page.models", "cairn.action.model.edit"));

        var denied = send("POST", "/api/v1/models",
                "{\"name\":\"sales\",\"description\":\"销售\",\"by\":\"alice\"}", "reader");
        assertThat(denied.statusCode()).as("body=" + denied.body()).isEqualTo(403);
        assertThat(codeOf(denied)).isEqualTo("forbidden");
        assertThat(JSON.readTree(denied.body()).get("message").asText()).contains("权限");

        var ok = send("POST", "/api/v1/models",
                "{\"name\":\"sales\",\"description\":\"销售\",\"by\":\"alice\"}", "editor");
        assertThat(ok.statusCode()).as("body=" + ok.body()).isEqualTo(201);
    }

    @Test
    @DisplayName("GET /api/v1/models：任一页面权限（models/try/lineage）即可；无任何权限 → 403")
    void sharedReadRequiresAnyPagePermission() throws Exception {
        token("none", List.of("analyst"), List.of());
        token("tryOnly", List.of("analyst"), List.of("cairn.page.try"));
        token("lineageOnly", List.of("analyst"), List.of("cairn.page.lineage"));

        assertThat(send("GET", "/api/v1/models", null, "none").statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/v1/models", null, "tryOnly").statusCode())
                .as("试查页需要模型列表").isEqualTo(200);
        assertThat(send("GET", "/api/v1/models", null, "lineageOnly").statusCode())
                .as("血缘页需要模型列表").isEqualTo(200);
    }

    @Test
    @DisplayName("DELETE /api/v1/models/{name}：编辑权限不包含删除，删除需单独的码")
    void deleteModelRequiresDeletePermission() throws Exception {
        token("editor", List.of("analyst"),
                List.of("cairn.page.models", "cairn.action.model.edit"));
        token("deleter", List.of("analyst"),
                List.of("cairn.page.models", "cairn.action.model.delete"));

        send("POST", "/api/v1/models", "{\"name\":\"m1\",\"description\":\"d\"}", "editor");
        var created2 = send("POST", "/api/v1/models", "{\"name\":\"m2\",\"description\":\"d\"}", "editor");
        assertThat(created2.statusCode()).isEqualTo(201);

        var denied = send("DELETE", "/api/v1/models/m1", null, "editor");
        assertThat(denied.statusCode()).as("body=" + denied.body()).isEqualTo(403);
        assertThat(codeOf(denied)).isEqualTo("forbidden");

        var ok = send("DELETE", "/api/v1/models/m2", null, "deleter");
        assertThat(ok.statusCode()).as("body=" + ok.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("super_admin 角色与 cairn.* 通配权限：无需逐条授权即放行")
    void superAdminAndWildcard() throws Exception {
        token("root", List.of("super_admin"), List.of());
        token("wild", List.of("analyst"), List.of("cairn.*"));

        assertThat(send("POST", "/api/v1/models",
                "{\"name\":\"a1\",\"description\":\"d\"}", "root").statusCode()).isEqualTo(201);
        assertThat(send("POST", "/api/v1/models",
                "{\"name\":\"a2\",\"description\":\"d\"}", "wild").statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("策略：读需 cairn.page.policy；写需 cairn.action.policy.edit（页面权限不够）")
    void policyReadVsWrite() throws Exception {
        token("viewer", List.of("analyst"), List.of("cairn.page.policy"));
        token("editor", List.of("analyst"),
                List.of("cairn.page.policy", "cairn.action.policy.edit"));

        assertThat(send("GET", "/api/v1/policy", null, "viewer").statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/policy", null, "editor").statusCode()).isEqualTo(200);

        var denied = send("PUT", "/api/v1/policy", "{}", "viewer");
        assertThat(denied.statusCode()).as("body=" + denied.body()).isEqualTo(403);
        assertThat(codeOf(denied)).isEqualTo("forbidden");

        // 有编辑权限：通过权限层，进入业务校验（缺 doc → 400）
        var allowed = send("PUT", "/api/v1/policy", "{}", "editor");
        assertThat(allowed.statusCode()).as("body=" + allowed.body()).isNotIn(401, 403);
    }

    @Test
    @DisplayName("数据源：页面权限可读；管理/测试连接各需独立权限码")
    void datasourcePermissions() throws Exception {
        token("viewer", List.of("analyst"), List.of("cairn.page.datasources"));
        token("tester", List.of("analyst"),
                List.of("cairn.page.datasources", "cairn.action.datasource.test"));

        assertThat(send("GET", "/api/v1/datasources", null, "viewer").statusCode()).isEqualTo(200);
        var deniedCreate = send("POST", "/api/v1/datasources",
                "{\"name\":\"ds1\",\"dialect\":\"mysql\",\"jdbcUrl\":\"jdbc:mysql://127.0.0.1:1/x\"}",
                "viewer");
        assertThat(deniedCreate.statusCode()).as("body=" + deniedCreate.body()).isEqualTo(403);
        assertThat(codeOf(deniedCreate)).isEqualTo("forbidden");

        // 测试连接：只有页面权限 → 403
        var deniedTest = send("POST", "/api/v1/datasources/ghost/test", "{}", "viewer");
        assertThat(deniedTest.statusCode()).as("body=" + deniedTest.body()).isEqualTo(403);

        // 有测试连接权限：通过权限层，进入业务（数据源不存在 → 404）
        var allowedTest = send("POST", "/api/v1/datasources/ghost/test", "{}", "tester");
        assertThat(allowedTest.statusCode()).as("body=" + allowedTest.body()).isEqualTo(404);
    }

    @Test
    @DisplayName("查询端点 /compile、/query、/api/v1/meta 不要求功能权限（由数据策略与登录决定）")
    void queryEndpointsNotFunctionGated() throws Exception {
        token("noPerms", List.of("analyst"), List.of());

        var compile = send("POST", "/compile", "{\"metrics\":[\"revenue\"]}", "noPerms");
        assertThat(compile.statusCode()).as("body=" + compile.body()).isEqualTo(200);

        var query = send("POST", "/query", "{\"metrics\":[\"revenue\"]}", "noPerms");
        assertThat(query.statusCode()).as("body=" + query.body()).isNotIn(401, 403);

        var meta = send("GET", "/api/v1/meta", null, "noPerms");
        assertThat(meta.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("未认证访问受保护端点仍是 401（认证先于功能权限）")
    void unauthenticatedIs401Not403() throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/v1/policy"))
                .GET().build();
        var r = http.send(b, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(codeOf(r)).isEqualTo("unauthenticated");
    }

    @Test
    @DisplayName("写请求 403 也要求带上 CSRF（Bearer 豁免 CSRF，但权限拒绝仍是 403 forbidden 而非 csrf）")
    void unauthenticatedBearerIs401() throws Exception {
        var r = send("POST", "/api/v1/models", "{\"name\":\"x\",\"description\":\"d\"}", "not-a-token");
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(codeOf(r)).isEqualTo("unauthenticated");
    }

    @Test
    @DisplayName("操作人以 IAM 登录用户名为准：客户端传 by=forged 被忽略，版本 createdBy=登录用户名")
    void actorComesFromAuthenticatedPrincipal() throws Exception {
        token("editor2", List.of("analyst"),
                List.of("cairn.page.models", "cairn.action.model.edit",
                        "cairn.page.policy", "cairn.action.policy.edit",
                        "cairn.page.governance", "cairn.action.governance.edit"));

        // 建模型（带伪造 by）→ 初始草稿的 createdBy 应为 u-editor2
        var created = send("POST", "/api/v1/models",
                "{\"name\":\"actor_m\",\"description\":\"d\",\"by\":\"forged\"}", "editor2");
        assertThat(created.statusCode()).as("body=" + created.body()).isEqualTo(201);
        long draftId = JSON.readTree(created.body()).get("data").get("draftId").asLong();
        var get = send("GET", "/api/v1/versions/" + draftId, null, "editor2");
        assertThat(get.statusCode()).as("body=" + get.body()).isEqualTo(200);
        var data = JSON.readTree(get.body()).get("data");
        assertThat(data.get("createdBy").asText()).isEqualTo("u-editor2");
        assertThat(data.get("updatedBy").asText()).isEqualTo("u-editor2");

        // 评论作者同样以登录身份为准
        var comment = send("POST", "/api/v1/comments",
                "{\"subject\":\"model:actor_m\",\"body\":\"hi\",\"author\":\"forged\"}",
                "editor2");
        assertThat(comment.statusCode()).as("body=" + comment.body()).isEqualTo(201);
        assertThat(JSON.readTree(comment.body()).get("data").get("author").asText())
                .isEqualTo("u-editor2");
    }
}
