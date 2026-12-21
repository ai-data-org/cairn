package com.liusongbo.cairn.web;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 配置台端点契约：每条路径 × 每个 HTTP 方法 →（状态码, code）。
 *
 * <h2>这份测试为什么存在</h2>
 *
 * <p>它**不是**在测某个端点的业务逻辑（那是 {@code AdminApiTest}
 * 的事）。它测的是**路由表面的形状**：
 *
 * <ul>
 *   <li>每一条路径接受哪些方法</li>
 *   <li>不接受的方法返回 405 + {@code code:"method"}（而不是 404 或 500）</li>
 *   <li>不存在/不合法的 id 返回什么状态码与 code</li>
 *   <li>错误响应里 {@code code} 字段是什么字符串</li>
 * </ul>
 *
 * <p>迁移到 Spring MVC 的过程中（见 {@code docs/plans/endpoint-to-spring-mvc.md}）
 * 这些行为要被「搬」过去。没有这份基线，「搬」就只能靠读代码猜 ——
 * 一旦什么地方漂移了，要等前端或用户踩到才发现。
 *
 * <h2>为什么用「最小请求体 {}」而不是真实入参</h2>
 *
 * <p>只是为了走到「路由已匹配、进入 handler」这一步。真实业务路径
 * 里 400（缺字段）也是有效基线 —— 它证明了路由通了、handler 在跑。
 * 要它返回 200 的话每条路径都要造一份完整数据，那会让这份测试
 * 变成业务测试，而业务测试已经存在。
 *
 * <p><b>不测 200 响应的 body</b>（除了结构上必然是 {} 的 meta/try/check），
 * 因为这里不构造业务数据。200 的业务语义由各自的业务测试覆盖。
 *
 * <h2>维护规则</h2>
 *
 * <p>改了路由（加端点、改方法、改错误码）时**必须同步改这张表**。
 * 它不是快照 —— 它是「我们承诺的契约」。
 */
@DisplayName("配置台路由契约")
class AdminRouteContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private javax.sql.DataSource ds;
    private CairnApplication.Running admin;
    private final HttpClient http = HttpClient.newHttpClient();
    private String base;

    @BeforeEach
    void start() throws Exception {
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:contract" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        ds = h2;
        admin = CairnApplication.start(CairnApplication.Config.ofDataSource(ds, 0)
                .adminDialect("mysql"));
        base = "http://127.0.0.1:" + admin.port();
    }

    @AfterEach
    void stop() throws Exception {
        admin.stop();
    }

    // ── 测法 ──

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json");
        if (method.equals("GET") || method.equals("DELETE")) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(
                    body == null ? "{}" : body, StandardCharsets.UTF_8));
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String codeOf(HttpResponse<String> r) {
        try {
            JsonNode n = JSON.readTree(r.body());
            return n.has("code") ? n.get("code").asText() : "";
        } catch (Exception e) {
            return "?";
        }
    }

    /**
     * 断言一条路径在四种方法下的（状态码, code）。code 为空表示不检查。
     *
     * <p>所有端点都已在 {@code /api/v1/**} 下由 Spring MVC 控制器路由。
     */
    private void expect(String path, String[][] expected) throws Exception {
        String[] methods = {"GET", "POST", "PUT", "DELETE"};
        String modern = path.startsWith("/admin") ? "/api/v1" + path.substring("/admin".length()) : path;
        for (String p : new String[]{modern}) {
            for (int i = 0; i < methods.length; i++) {
                String m = methods[i];
                int wantStatus = Integer.parseInt(expected[i][0]);
                String wantCode = expected[i].length > 1 ? expected[i][1] : null;

                var r = call(m, p, null);
                String actual = r.statusCode() + (wantCode == null ? "" : ":" + codeOf(r));
                String target = wantStatus + (wantCode == null ? "" : ":" + wantCode);

                assertThat(r.statusCode())
                        .as("%s %s → 期望 %s，实际 %d，body=%s",
                                m, p, target, r.statusCode(), r.body())
                        .isEqualTo(wantStatus);
                if (wantCode != null) {
                    assertThat(codeOf(r))
                            .as("%s %s → code 期望 %s，实际 %s，body=%s",
                                    m, p, wantCode, codeOf(r), r.body())
                            .isEqualTo(wantCode);
                }
            }
        }
    }

    private static String[] st(int status) {
        return new String[]{String.valueOf(status)};
    }

    private static String[] st(int status, String code) {
        return new String[]{String.valueOf(status), code};
    }

    // ── 只读端点：GET 200，其它 405 method ──

    @Test
    @DisplayName("只读端点：GET 200，其它方法 405 method")
    void readOnlyEndpoints() throws Exception {
        // (路径, GET 的状态码, code)
        Map<String, String[]> cases = new LinkedHashMap<>();
        cases.put("/admin/meta", new String[]{"200", ""});
        cases.put("/admin/concepts", new String[]{"200", ""});
        cases.put("/admin/lineage", new String[]{"200", ""});
        cases.put("/admin/audit", new String[]{"200", ""});
        cases.put("/admin/health", new String[]{"200", ""});
        cases.put("/admin/search", new String[]{"200", ""});

        for (var e : cases.entrySet()) {
            String modern = "/api/v1" + e.getKey().substring("/admin".length());
            for (String path : new String[]{modern}) {
                int status = Integer.parseInt(e.getValue()[0]);
                String code = e.getValue()[1];
                // GET：状态码（200 的 body 形状由业务测试管）
                var r = call("GET", path, null);
                assertThat(r.statusCode()).as("GET %s", path).isEqualTo(status);
                if (!code.isEmpty()) {
                    assertThat(codeOf(r)).as("GET %s code", path).isEqualTo(code);
                }
                // 其余三种方法统一 405 method
                for (String m : new String[]{"POST", "PUT", "DELETE"}) {
                    var x = call(m, path, null);
                    assertThat(x.statusCode()).as("%s %s", m, path).isEqualTo(405);
                    assertThat(codeOf(x)).as("%s %s code", m, path).isEqualTo("method");
                }
            }
        }
    }

    // ── 集合资源 ──

    @Test
    @DisplayName("/admin/models：GET 200、POST 缺 name → 400 bad_request、PUT/DELETE 405 method")
    void modelsCollection() throws Exception {
        expect("/admin/models", new String[][]{
                st(200), st(400, "bad_request"), st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/ontologies：GET 200、POST 缺 name → 400、PUT/DELETE 405 method")
    void ontologiesCollection() throws Exception {
        expect("/admin/ontologies", new String[][]{
                st(200), st(400, "bad_request"), st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/datasources：GET 200、POST 缺 name → 400、PUT/DELETE 405 method")
    void datasourcesCollection() throws Exception {
        expect("/admin/datasources", new String[][]{
                st(200), st(400, "bad_request"), st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/policy：GET 200、PUT 缺 doc → 400、POST/DELETE 405 method")
    void policySingleton() throws Exception {
        expect("/admin/policy", new String[][]{
                st(200), st(405, "method"), st(400, "bad_request"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/owners：GET 200、PUT 缺 model → 400 bad_request、POST/DELETE 405 method")
    void ownersCollection() throws Exception {
        expect("/admin/owners", new String[][]{
                st(200), st(405, "method"), st(400, "bad_request"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/comments：GET 缺 subject → 400、POST 缺 subject → 400、PUT/DELETE 405 method")
    void commentsCollection() throws Exception {
        expect("/admin/comments", new String[][]{
                st(400, "bad_request"), st(400, "bad_request"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/comments/for-model：GET 缺 model → 400、其余 405 method")
    void commentsForModel() throws Exception {
        expect("/admin/comments/for-model", new String[][]{
                st(400, "bad_request"), st(405, "method"),
                st(405, "method"), st(405, "method")});
    }

    // ── 动作型端点 ──

    @Test
    @DisplayName("/api/v1/try：POST 缺 query → 400 bad_request、其余 405 method")
    void tryEndpoint() throws Exception {
        expect("/admin/try", new String[][]{
                st(405, "method"), st(400, "bad_request"), st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/health/run：POST 200、其余 405 method")
    void healthRun() throws Exception {
        expect("/admin/health/run", new String[][]{
                st(405, "method"), st(200), st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/health/history：GET 缺 model → 400、其余 405 method")
    void healthHistory() throws Exception {
        expect("/admin/health/history", new String[][]{
                st(400, "bad_request"), st(405, "method"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/policy/rules：GET 200、POST 缺 name → 400、PUT/DELETE 405 method")
    void policyRulesCollection() throws Exception {
        expect("/admin/policy/rules", new String[][]{
                st(200), st(400, "bad_request"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/policy/rules/{id}：PUT 缺 name → 400；DELETE 不存在 → 404；GET/POST 405 method")
    void policyRuleById() throws Exception {
        expect("/admin/policy/rules/999", new String[][]{
                st(405, "method"), st(405, "method"),
                st(400, "bad_request"), st(404, "not_found")});
    }

    @Test
    @DisplayName("/admin/policy/rules/reorder：POST 缺 ids → 400 bad_request、其余 405 method")
    void policyRulesReorder() throws Exception {
        expect("/admin/policy/rules/reorder", new String[][]{
                st(405, "method"), st(400, "bad_request"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/policy/matrix：GET 200、其余 405 method")
    void policyMatrix() throws Exception {
        expect("/admin/policy/matrix", new String[][]{
                st(200), st(405, "method"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/policy/structure：POST 缺 parsed → 400 bad_request、其余 405 method")
    void policyStructure() throws Exception {
        expect("/admin/policy/structure", new String[][]{
                st(405, "method"), st(400, "bad_request"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/audit/rejection-stats：GET 200（可用=false 表未建时也是 200）、其余 405 method")
    void auditRejectionStats() throws Exception {
        expect("/api/v1/audit/rejection-stats", new String[][]{
                st(200), st(405, "method"), st(405, "method"), st(405, "method")});

        var r = call("GET", "/api/v1/audit/rejection-stats?days=7", null);
        var data = JSON.readTree(r.body()).get("data");
        assertThat(data.has("available")).isTrue();
    }

    @Test
    @DisplayName("/api/v1/cluster/status：GET 200（读取同步状态）、其余 405 method")
    void clusterStatus() throws Exception {
        expect("/api/v1/cluster/status", new String[][]{
                st(200), st(405, "method"), st(405, "method"), st(405, "method")});

        var r = call("GET", "/api/v1/cluster/status", null);
        var data = JSON.readTree(r.body()).get("data");
        assertThat(data.has("syncCount")).isTrue();
        assertThat(data.has("syncIntervalMs")).isTrue();
        assertThat(data.has("syncOnRequest")).isTrue();
        assertThat(data.has("lastError")).isTrue();
        assertThat(data.get("syncCount").asInt()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("/api/v1/iam/roles、/users：GET 200（IAM 关闭时 enabled=false）、其余 405 method")
    void iamDirectoryEndpoints() throws Exception {
        expect("/api/v1/iam/roles", new String[][]{
                st(200), st(405, "method"), st(405, "method"), st(405, "method")});
        expect("/api/v1/iam/users", new String[][]{
                st(200), st(405, "method"), st(405, "method"), st(405, "method")});

        var r = call("GET", "/api/v1/iam/roles", null);
        assertThat(JSON.readTree(r.body()).get("data").get("enabled").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("/admin/policy/check：POST 200（只填默认身份即可试算）、其余 405 method")
    void policyCheck() throws Exception {
        expect("/admin/policy/check", new String[][]{
                st(405, "method"), st(200), st(405, "method"), st(405, "method")});
    }

    // ── 路径参数：不存在 / 不合法 ──

    @Test
    @DisplayName("/api/v1/models/{name}：GET/POST/PUT → 405 method；DELETE 不存在 → 404 not_found")
    void modelByName() throws Exception {
        expect("/api/v1/models/ghost", new String[][]{
                st(405, "method"), st(405, "method"),
                st(405, "method"), st(404, "not_found")});
    }

    @Test
    @DisplayName("/admin/models/{name}/versions：GET/POST 找不到模型 → 404 not_found；PUT/DELETE 405 method")
    void versionsOfModel() throws Exception {
        expect("/admin/models/ghost/versions", new String[][]{
                st(404, "not_found"), st(404, "not_found"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/ontologies/{name}：GET/POST/PUT → 405 method；DELETE 不存在 → 404 not_found")
    void ontologyByName() throws Exception {
        expect("/api/v1/ontologies/ghost", new String[][]{
                st(405, "method"), st(405, "method"),
                st(405, "method"), st(404, "not_found")});
    }

    @Test
    @DisplayName("/admin/ontologies/{name}/versions：GET/POST 找不到本体 → 404 not_found；PUT/DELETE 405 method")
    void versionsOfOntology() throws Exception {
        expect("/admin/ontologies/ghost/versions", new String[][]{
                st(404, "not_found"), st(404, "not_found"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/datasources/{name}：PUT/DELETE 找不到 → 404 not_found；GET/POST 405 method")
    void datasourceByName() throws Exception {
        expect("/admin/datasources/ghost", new String[][]{
                st(405, "method"), st(405, "method"),
                st(404, "not_found"), st(404, "not_found")});
    }

    @Test
    @DisplayName("/api/v1/datasources/{name}/test：POST 找不到 → 404 not_found；其余方法 405 method")
    void datasourceTest() throws Exception {
        expect("/api/v1/datasources/ghost/test", new String[][]{
                st(405, "method"), st(404, "not_found"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/owners/{model}/{metric}：GET/POST/PUT → 405 method；DELETE 不存在 → 404 not_found")
    void ownerByName() throws Exception {
        expect("/api/v1/owners/ghost/ghost", new String[][]{
                st(405, "method"), st(405, "method"),
                st(405, "method"), st(404, "not_found")});
    }

    // ── 版本资源（/admin/versions/{id}...） ──

    @Test
    @DisplayName("/admin/versions/{id}：GET 404 not_found、PUT 400 bad_request（先校验 body）、POST/DELETE 405 method")
    void versionById() throws Exception {
        expect("/admin/versions/999999", new String[][]{
                st(404, "not_found"), st(405, "method"),
                st(400, "bad_request"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/versions/{id}/publish：只有 POST；不存在 → 400 bad_request（先读 body 再查版本）")
    void versionPublish() throws Exception {
        expect("/admin/versions/999999/publish", new String[][]{
                st(405, "method"), st(400, "bad_request"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/versions/{id}/lint|preview|impact|structure|lineage：已声明方法查版本 → 404 not_found；未声明方法 → 405 method")
    void versionSubActionsCheckVersionFirst() throws Exception {
        // 业务动作走 POST（impact/structure/lineage 也接受 GET）；未声明的方法由 Spring 返回 405
        expect("/api/v1/versions/999999/lint", new String[][]{
                st(405, "method"), st(404, "not_found"), st(405, "method"), st(405, "method")});
        expect("/api/v1/versions/999999/preview", new String[][]{
                st(405, "method"), st(404, "not_found"), st(405, "method"), st(405, "method")});
        expect("/api/v1/versions/999999/impact", new String[][]{
                st(404, "not_found"), st(405, "method"), st(405, "method"), st(405, "method")});
        expect("/api/v1/versions/999999/structure", new String[][]{
                st(404, "not_found"), st(404, "not_found"), st(405, "method"), st(405, "method")});
        expect("/api/v1/versions/999999/lineage", new String[][]{
                st(404, "not_found"), st(405, "method"), st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/versions/{id}/concepts：只有 POST → 404 not_found；其余 405 method")
    void versionConcepts() throws Exception {
        expect("/admin/versions/999999/concepts", new String[][]{
                st(405, "method"), st(404, "not_found"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/versions/abc：已声明方法非法 id → 400 bad_request；未声明方法 → 405 method")
    void versionBadId() throws Exception {
        expect("/api/v1/versions/abc", new String[][]{
                st(400, "bad_request"), st(405, "method"),
                st(400, "bad_request"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/versions/{id}/unknown：未知子操作 → 404 not_found（所有方法）")
    void versionUnknownAction() throws Exception {
        expect("/admin/versions/999999/unknown", new String[][]{
                st(404, "not_found"), st(404, "not_found"),
                st(404, "not_found"), st(404, "not_found")});
    }

    // ── 本体版本资源 ──

    @Test
    @DisplayName("/admin/ontology-versions/{id}：GET 404 not_found、PUT 400 bad_request、POST/DELETE 405 method")
    void ontologyVersionById() throws Exception {
        expect("/admin/ontology-versions/999999", new String[][]{
                st(404, "not_found"), st(405, "method"),
                st(400, "bad_request"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/ontology-versions/{id}/publish：只有 POST；不存在 → 400 bad_request")
    void ontologyVersionPublish() throws Exception {
        expect("/admin/ontology-versions/999999/publish", new String[][]{
                st(405, "method"), st(400, "bad_request"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/ontology-versions/{id}/impact：GET 404 not_found；其余 405 method")
    void ontologyVersionImpact() throws Exception {
        expect("/admin/ontology-versions/999999/impact", new String[][]{
                st(404, "not_found"), st(405, "method"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/ontology-versions/{id}/structure：GET/POST 查版本 → 404 not_found；其余 405 method")
    void ontologyVersionStructure() throws Exception {
        expect("/api/v1/ontology-versions/999999/structure", new String[][]{
                st(404, "not_found"), st(404, "not_found"),
                st(405, "method"), st(405, "method")});
    }

    @Test
    @DisplayName("/api/v1/ontology-versions/abc：已声明方法非法 id → 400 bad_request；未声明方法 → 405 method")
    void ontologyVersionBadId() throws Exception {
        expect("/api/v1/ontology-versions/abc", new String[][]{
                st(400, "bad_request"), st(405, "method"),
                st(400, "bad_request"), st(405, "method")});
    }

    @Test
    @DisplayName("/admin/ontology-versions/{id}/unknown：未知子操作 → 404 not_found")
    void ontologyVersionUnknownAction() throws Exception {
        expect("/admin/ontology-versions/999999/unknown", new String[][]{
                st(404, "not_found"), st(404, "not_found"),
                st(404, "not_found"), st(404, "not_found")});
    }

    // ── 兜底 ──

    @Test
    @DisplayName("未知路径 → 404 not_found（所有方法）")
    void unknownPath() throws Exception {
        expect("/admin/nope", new String[][]{
                st(404, "not_found"), st(404, "not_found"),
                st(404, "not_found"), st(404, "not_found")});
    }

    @Test
    @DisplayName("错误封套形状：{\"code\",\"message\"}，不再有 status 字段")
    void errorEnvelopeShape() throws Exception {
        var r = call("GET", "/api/v1/nope", null);
        var body = JSON.readTree(r.body());

        assertThat(r.statusCode()).as("body=%s", r.body()).isEqualTo(404);
        assertThat(body.has("status")).as("body=%s", r.body()).isFalse();
        assertThat(body.get("code").asText()).isEqualTo("not_found");
        assertThat(body.get("message").asText()).isNotBlank();
    }

    @Test
    @DisplayName("405 也带错误封套（不是 Spring 的默认 HTML）")
    void methodNotAllowedIsJsonEnvelope() throws Exception {
        var r = call("POST", "/api/v1/meta", null);

        assertThat(r.statusCode()).isEqualTo(405);
        var body = JSON.readTree(r.body());
        assertThat(body.get("code").asText()).isEqualTo("method");
        assertThat(body.has("status")).isFalse();
    }

    // ── 新前缀 /api/v1：阶段 1 组 A ──

    @Test
    @DisplayName("GET /api/v1/meta：200 统一封套 {code:200,message:success,data}，无 status 字段")
    void apiV1MetaEnvelope() throws Exception {
        var r = call("GET", "/api/v1/meta", null);

        assertThat(r.statusCode()).isEqualTo(200);
        var body = JSON.readTree(r.body());
        assertThat(body.get("code").asInt()).isEqualTo(200);
        assertThat(body.get("message").asText()).isEqualTo("success");
        assertThat(body.get("data").get("dialect").asText()).isEqualTo("mysql");
        assertThat(body.has("status")).isFalse();
    }

    @Test
    @DisplayName("GET /api/v1/concepts：200 统一封套，data 带 ontologyName/empty/concepts/dangling")
    void apiV1ConceptsEnvelope() throws Exception {
        var r = call("GET", "/api/v1/concepts", null);

        assertThat(r.statusCode()).isEqualTo(200);
        var body = JSON.readTree(r.body());
        assertThat(body.get("code").asInt()).isEqualTo(200);
        assertThat(body.get("message").asText()).isEqualTo("success");
        var data = body.get("data");
        assertThat(data.has("ontologyName")).isTrue();
        assertThat(data.get("empty").asBoolean()).isTrue();
        assertThat(data.get("concepts").isArray()).isTrue();
        assertThat(data.get("danglingRefCount").asInt()).isZero();
        assertThat(data.get("dangling").isArray()).isTrue();
        assertThat(body.has("status")).isFalse();
    }

    @Test
    @DisplayName("/api/v1 的错误封套不带 status 字段（新封套，与老 /admin 的过渡期并存）")
    void apiV1ErrorEnvelopeHasNoStatus() throws Exception {
        var method = call("POST", "/api/v1/meta", null);
        assertThat(method.statusCode()).isEqualTo(405);
        var mb = JSON.readTree(method.body());
        assertThat(mb.get("code").asText()).isEqualTo("method");
        assertThat(mb.has("status")).isFalse();

        var notFound = call("GET", "/api/v1/nope", null);
        assertThat(notFound.statusCode()).isEqualTo(404);
        var nb = JSON.readTree(notFound.body());
        assertThat(nb.get("code").asText()).isEqualTo("not_found");
        assertThat(nb.has("status")).isFalse();
    }


}
