package com.liusongbo.cairn.web.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 配置管理端点的端到端测试：**真起 HTTP 服务**，用 HttpClient 打。
 *
 * <h2>为什么值得真起服务</h2>
 *
 * <p>这个端点有 2599 行、此前 0 覆盖。里面最容易错的不是业务逻辑
 * （那部分由 service 层测试覆盖），而是**协议层**：
 *
 * <ul>
 *   <li>哪个方法 + 哪个路径落到哪个分支</li>
 *   <li>状态码：404 / 405 / 409 / 400 分别对应什么情况</li>
 *   <li>乐观锁冲突返回 409 而不是 500</li>
 *   <li>预览**不返回数据**（ADR-0010）</li>
 * </ul>
 *
 * <p>这些只有走一遍 HTTP 才能验到。用 H2 内存库起真栈，比 mock
 * 更接近生产 —— 而 mocks 在这里验证不了「路由对不对」。
 */
@DisplayName("配置管理端点")
class AdminApiTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: m
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private static final ObjectMapper JSON = new ObjectMapper();

    private javax.sql.DataSource ds;
    private com.liusongbo.cairn.web.CairnApplication.Running admin;
    private final HttpClient http = HttpClient.newHttpClient();
    private String base;

    /** 测试主密钥（系统属性会泄漏给同 JVM 的后续测试，@AfterEach 必须清掉）。 */
    private static final String TEST_MASTER_KEY_PROP = "cairn.secret.master-key";

    @BeforeEach
    void start() throws Exception {
        // 测试数据源密码加密：给一个固定主密钥（通过系统属性绑定到 cairn.secret.master-key）
        System.setProperty(TEST_MASTER_KEY_PROP,
                java.util.Base64.getEncoder().encodeToString(new byte[32]));
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:admin" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        ds = h2;
        // 端口 0 让系统分配，避免与其他测试冲突；schema 由启动期的 runner 建好
        admin = com.liusongbo.cairn.web.CairnApplication.start(
                com.liusongbo.cairn.web.CairnApplication.Config.ofDataSource(ds, 0)
                        .adminDialect("mysql"));
        base = "http://127.0.0.1:" + admin.port();
    }

    @AfterEach
    void stop() throws Exception {
        try {
            admin.stop();
        } finally {
            // 不清掉的话，同 JVM 里后跑的 CairnPropertiesTest.yamlDefaults 会读到这个密钥
            System.clearProperty(TEST_MASTER_KEY_PROP);
        }
    }

    /** 直接查/改 Cairn 库（绕过 API 造测试数据）。 */
    private Connection conn() throws Exception {
        return ds.getConnection();
    }

    // ── HTTP 辅助 ──

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json");
        var req = body == null ? b.POST(HttpRequest.BodyPublishers.noBody())
                : b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> del(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path))
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 成功响应取统一封套里的 data；错误响应直接返回封套本体（code/message/details）。 */
    private JsonNode json(HttpResponse<String> r) throws Exception {
        JsonNode n = JSON.readTree(r.body());
        if (n.has("data") && n.get("code").isNumber()) {
            return n.get("data");
        }
        return n;
    }

    @Nested
    @DisplayName("基础路由")
    class Routing {

        @Test
        @DisplayName("/api/v1/meta 返回方言")
        void meta() throws Exception {
            var r = get("/api/v1/meta");

            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(json(r).get("dialect").asText()).isEqualTo("mysql");
        }

        @Test
        @DisplayName("GET /api/v1/models 列出初始的 default 模型")
        void listModels() throws Exception {
            var r = get("/api/v1/models");

            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).contains("default");
        }

        @Test
        @DisplayName("方法不对返回 405，而不是静默当 GET 处理")
        void wrongMethod() throws Exception {
            var r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/meta"))
                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertThat(r.statusCode()).isEqualTo(405);
        }

        @Test
        @DisplayName("未知路径返回 404")
        void unknownPath() throws Exception {
            assertThat(get("/api/v1/nope").statusCode()).isEqualTo(404);
        }
    }

    @Nested
    @DisplayName("建模型 → 建草稿 → 编辑 → 预览 → 发布")
    class Lifecycle {

        /** 建草稿后的句柄：id 与当前 rev。**rev 必须跟踪** —— 每次写都会变。 */
        private record Draft(long id, int rev) {
        }

        /** 建一个新模型并返回它第一个草稿。 */
        private Draft newDraft(String name) throws Exception {
            var created = post("/api/v1/models",
                    "{\"name\":\"" + name + "\",\"description\":\"t\"}");
            assertThat(created.statusCode()).isEqualTo(201);
            // 建草稿需要初始 doc；乐观锁字段叫 rev（不是 expectedRev）
            String seed = "version: \"0.3.0.dev0\"\nname: " + name
                    + "\ndatasets:\n  - name: seed\n    source: dw.seed\n"
                    + "    primary_key: [id]\n    fields:\n      - name: id\n"
                    + "        expression: {sql: id}\n";
            var seedBody = JSON.createObjectNode().put("doc", seed);
            var versions = post("/api/v1/models/" + name + "/versions", seedBody.toString());
            assertThat(versions.statusCode()).as("建草稿失败：%s", versions.body())
                    .isEqualTo(201);
            var vj = json(versions);
            return new Draft(vj.get("id").asLong(), vj.get("rev").asInt());
        }

        /** 把草稿内容替换成给定模型，返回新 rev。 */
        private int write(Draft d, String doc) throws Exception {
            var body = JSON.createObjectNode()
                    .put("doc", doc)
                    .put("rev", d.rev());
            var r = put("/api/v1/versions/" + d.id(), body.toString());
            assertThat(r.statusCode()).as("更新草稿失败：%s", r.body()).isEqualTo(200);
            return json(r).get("rev").asInt();
        }

        @Test
        @DisplayName("**新建模型立刻有一个草稿** —— 否则详情页打开是空的，什么都编辑不了")
        void createIncludesDraft() throws Exception {
            // 真 bug（与本体同一个）：只插模型行时，列表里能看到，
            // 点「打开」后没有任何版本 —— 不能编辑也不能发布。
            var created = post("/api/v1/models", "{\"name\":\"fresh\",\"description\":\"t\"}");

            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(json(created).get("draftId").asLong())
                    .as("响应里要直接给出草稿 id，界面才能打开它")
                    .isPositive();

            var versions = json(get("/api/v1/models/fresh/versions"));
            assertThat(versions.get("versions")).hasSize(1);
            assertThat(versions.get("versions").get(0).get("status").asText())
                    .isEqualTo("DRAFT");
        }

        @Test
        @DisplayName("自动建的草稿有可解析的内容，描述里的冒号/# 不会写坏文档")
        void createdDraftIsUsable() throws Exception {
            post("/api/v1/models",
                    "{\"name\":\"fresh2\",\"description\":\"走查: 含冒号 #1\"}");

            var fresh2 = json(get("/api/v1/models/fresh2/versions"))
                    .get("versions").get(0);
            long id = fresh2.get("id").asLong();

            var lint = post("/api/v1/versions/" + id + "/lint", null);
            assertThat(lint.statusCode())
                    .as("刚建出来的草稿应该能体检：%s", lint.body())
                    .isEqualTo(200);

            assertThat(json(get("/api/v1/versions/" + id)).get("doc").asText())
                    .contains("含冒号 #1");
        }

        @Test
        @DisplayName("完整流程：草稿 → 编辑 → 预览出 SQL → 发布后才有已发布版本")
        void fullFlow() throws Exception {
            var draft = newDraft("sales");
            write(draft, MODEL);

            // 预览：编译成 SQL，但**没有数据**
            var preview = post("/api/v1/versions/" + draft.id() + "/preview",
                    "{\"metrics\":[\"revenue\"],\"groupBy\":[\"orders.region\"]}");
            assertThat(preview.statusCode()).isEqualTo(200);
            var pj = json(preview);
            assertThat(pj.get("draft").asBoolean()).isTrue();
            assertThat(pj.get("status").asText()).isEqualTo("compiled");
            assertThat(pj.get("sql").asText()).contains("SELECT");
            assertThat(pj.has("rows"))
                    .as("草稿预览绝不能返回数据 —— 见 ADR-0010")
                    .isFalse();

            // 发布
            var published = post("/api/v1/versions/" + draft.id() + "/publish", null);
            assertThat(published.statusCode()).isEqualTo(200);

            var versions = get("/api/v1/models/sales/versions");
            assertThat(json(versions).toString()).contains("PUBLISHED");
        }

        @Test
        @DisplayName("乐观锁冲突返回 409，不是 500")
        void optimisticLockConflict() throws Exception {
            var draft = newDraft("lock");
            int rev = write(draft, MODEL);

            // 用已经过期的 rev 再写一次
            var body = JSON.createObjectNode().put("doc", MODEL).put("rev", rev - 1);
            var r = put("/api/v1/versions/" + draft.id(), body.toString());

            assertThat(r.statusCode()).isEqualTo(409);
        }

        @Test
        @DisplayName("体检能指出缺基数的关系，而不是笼统说「有问题」")
        void lintFindsProblems() throws Exception {
            var draft = newDraft("lintme");
            String bad = """
                    version: "0.3.0.dev0"
                    name: bad
                    datasets:
                      - name: a
                        source: dw.a
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                      - name: b
                        source: dw.b
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                      - name: c
                        source: dw.c
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                    relationships:
                      - name: a_b
                        from: a
                        to: b
                        from_columns: [id]
                        to_columns: [id]
                        cardinality: MANY_TO_ONE
                      - name: b_c
                        from: b
                        to: c
                        from_columns: [id]
                        to_columns: [id]
                    """;
            write(draft, bad);

            var lint = post("/api/v1/versions/" + draft.id() + "/lint", null);

            assertThat(lint.statusCode()).isEqualTo(200);
            var lj = json(lint);
            assertThat(lj.get("ok").asBoolean()).isFalse();
            assertThat(lj.get("findings").toString()).contains("b_c");
        }

        @Test
        @DisplayName("加载不了的空模型连保存都过不去 —— 坏东西进不了库")
        void invalidModelRejectedAtSave() throws Exception {
            var draft = newDraft("broken");

            var body = JSON.createObjectNode()
                    .put("doc", "version: \"0.3.0.dev0\"\nname: broken\n")
                    .put("rev", draft.rev());
            var r = put("/api/v1/versions/" + draft.id(), body.toString());

            assertThat(r.statusCode()).isEqualTo(400);
            assertThat(r.body()).contains("datasets 不能为空");
        }

        @Test
        @DisplayName("不存在的版本返回 404")
        void missingVersion() throws Exception {
            assertThat(get("/api/v1/versions/99999").statusCode()).isEqualTo(404);
        }

        @Test
        @DisplayName("未经预览直接发布也可以 —— 预览不是发布的前置条件")
        void publishWithoutPreview() throws Exception {
            var draft = newDraft("direct");
            write(draft, MODEL);

            assertThat(post("/api/v1/versions/" + draft.id() + "/publish", null).statusCode())
                    .isEqualTo(200);
        }
    }

    @Nested
    @DisplayName("删除（软删除）")
    class Deletion {

        @Test
        @DisplayName("删模型：从列表消失，发布历史仍在库里")
        void deleteModelKeepsHistory() throws Exception {
            post("/api/v1/models", "{\"name\":\"gone\",\"description\":\"t\"}");
            var created = post("/api/v1/models/gone/versions",
                    JSON.createObjectNode().put("doc", MODEL).toString());
            long vid = json(created).get("id").asLong();
            post("/api/v1/versions/" + vid + "/publish", null);

            var r = del("/api/v1/models/gone");

            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(json(r).get("wasPublished").asBoolean())
                    .as("删已发布的模型要能告知后果").isTrue();
            // 列表里没有了
            assertThat(get("/api/v1/models").body()).doesNotContain("\"gone\"");
            // 但发布记录还在 —— 这是回溯事故的唯一证据
            try (var st = conn().prepareStatement(
                    "SELECT COUNT(*) FROM cairn_model_release WHERE model_id = ?")) {
                st.setLong(1, json(created) == null ? 0 : modelIdOf("gone"));
                // 模型已被软删，findModelByName 找不到它 —— 直接查原始表
                try (var rs = st.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isGreaterThan(0);
                }
            }
        }

        /** 软删后列表中查不到，直接读原始表拿 id 用于断言历史。 */
        private long modelIdOf(String name) throws Exception {
            try (var ps = conn().prepareStatement(
                    "SELECT id FROM cairn_model WHERE name = ?")) {
                ps.setString(1, name);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }

        @Test
        @DisplayName("删不存在的模型 → 404")
        void deleteMissingModel() throws Exception {
            assertThat(del("/api/v1/models/nope").statusCode()).isEqualTo(404);
        }

        @Test
        @DisplayName("**删正在生效的本体 → 409** —— 否则概念闭包静默变空")
        void cannotDeleteActiveOntology() throws Exception {
            // 先发布一个本体，让它成为生效的那个
            post("/api/v1/ontologies", "{\"name\":\"live\",\"description\":\"t\"}");
            var draft = post("/api/v1/ontologies/live/versions",
                    JSON.createObjectNode().put("doc",
                            "ontology:\n  - {concept: Dept, type: EntityType}\n").toString());
            long oid = json(draft).get("id").asLong();
            post("/api/v1/ontology-versions/" + oid + "/publish", null);

            var r = del("/api/v1/ontologies/live");

            assertThat(r.statusCode()).isEqualTo(409);
            assertThat(json(r).get("message").asText()).contains("正在生效");
        }

        @Test
        @DisplayName("删非生效的本体 → 200，从列表消失")
        void deletesInactiveOntology() throws Exception {
            // 两个本体都发布，最近发布的生效，先发布的可以删
            post("/api/v1/ontologies", "{\"name\":\"older\",\"description\":\"t\"}");
            var d1 = post("/api/v1/ontologies/older/versions",
                    JSON.createObjectNode().put("doc",
                            "ontology:\n  - {concept: A, type: EntityType}\n").toString());
            post("/api/v1/ontology-versions/" + json(d1).get("id").asLong() + "/publish", null);

            Thread.sleep(1100);
            post("/api/v1/ontologies", "{\"name\":\"newer\",\"description\":\"t\"}");
            var d2 = post("/api/v1/ontologies/newer/versions",
                    JSON.createObjectNode().put("doc",
                            "ontology:\n  - {concept: B, type: EntityType}\n").toString());
            post("/api/v1/ontology-versions/" + json(d2).get("id").asLong() + "/publish", null);

            var r = del("/api/v1/ontologies/older");

            assertThat(r.statusCode()).as("body=%s", r.body()).isEqualTo(200);
            assertThat(get("/api/v1/ontologies").body()).doesNotContain("\"older\"");
        }

        @Test
        @DisplayName("删一个从未发布的本体 → 200")
        void deletesNeverPublishedOntology() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"draftonly\",\"description\":\"t\"}");

            assertThat(del("/api/v1/ontologies/draftonly").statusCode()).isEqualTo(200);
            assertThat(get("/api/v1/ontologies").body()).doesNotContain("draftonly");
        }
    }

    @Nested
    @DisplayName("发布时表存在性校验")
    class TableCheckOnPublish {

        private java.sql.Connection bizConn;

        /** 造一个业务库（H2），里面只有一张 orders 表。 */
        private void setUpBizDb() throws Exception {
            bizConn = java.sql.DriverManager.getConnection(
                    "jdbc:h2:mem:biz" + System.nanoTime()
                            + ";DB_CLOSE_DELAY=-1;MODE=MySQL", "sa", "");
            try (var st = bizConn.createStatement()) {
                st.execute("CREATE TABLE orders (order_id INT PRIMARY KEY)");
            }
            // 注入：发布时用这条连接查表
            admin.setTableCheckConnection(() -> bizConn);
        }

        @org.junit.jupiter.api.AfterEach
        void closeBiz() throws Exception {
            if (bizConn != null && !bizConn.isClosed()) {
                bizConn.close();
            }
        }

        private String doc(String... sources) {
            StringBuilder sb = new StringBuilder("version: \"0.3.0.dev0\"\nname: t\ndatasets:\n");
            for (int i = 0; i < sources.length; i++) {
                sb.append("  - name: ds").append(i).append("\n")
                        .append("    source: ").append(sources[i]).append("\n")
                        .append("    primary_key: [id]\n")
                        .append("    fields:\n")
                        .append("      - name: id\n")
                        .append("        expression: {sql: id}\n");
            }
            return sb.toString();
        }

        private long draft(String name, String d) throws Exception {
            post("/api/v1/models", "{\"name\":\"" + name + "\",\"description\":\"t\"}");
            var created = post("/api/v1/models/" + name + "/versions",
                    JSON.createObjectNode().put("doc",
                            "version: \"0.3.0.dev0\"\nname: " + name
                                    + "\ndatasets:\n  - name: seed\n    source: dw.seed\n"
                                    + "    primary_key: [id]\n    fields:\n      - name: id\n"
                                    + "        expression: {sql: id}\n").toString());
            long id = json(created).get("id").asLong();
            int rev = json(created).get("rev").asInt();
            put("/api/v1/versions/" + id,
                    JSON.createObjectNode().put("doc", d).put("rev", rev).toString());
            return id;
        }

        @Test
        @DisplayName("表不存在 → 发布被拒（422 missing_table），并指明 dataset 与 source")
        void blocksMissingTable() throws Exception {
            setUpBizDb();
            long id = draft("m1", doc("orders", "ordrs"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).isEqualTo(422);
            var body = json(r);
            assertThat(body.get("code").asText()).isEqualTo("missing_table");
            // 明细在 details 里 —— 前端的 http 层只透传 details
            assertThat(body.get("details").get("missing").toString())
                    .contains("ordrs").contains("ds1");
        }

        @Test
        @DisplayName("表都存在 → 发布成功，响应里说「验了 N 张」")
        void passesWhenAllExist() throws Exception {
            setUpBizDb();
            long id = draft("m2", doc("orders"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).as("body=%s", r.body()).isEqualTo(200);
            assertThat(json(r).get("tableCheck").get("skipped").asBoolean()).isFalse();
            assertThat(json(r).get("tableCheck").get("checkedDatasets").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("没有业务库 → **跳过而不拒绝**，响应里明确说没验")
        void skipsWithoutBusinessDb() throws Exception {
            // 不注入连接，默认的 openFromEnv 在测试环境没有 CAIRN_JDBC_URL
            admin.setTableCheckConnection(() -> null);
            long id = draft("m3", doc("any_table"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode())
                    .as("没配库不该让发布失败 —— 发布只写配置库")
                    .isEqualTo(200);
            var tc = json(r).get("tableCheck");
            assertThat(tc.get("skipped").asBoolean())
                    .as("必须说清「没验」，不能让用户以为验过了").isTrue();
            assertThat(tc.get("reason").asText()).contains("无法校验");
        }

        @Test
        @DisplayName("配置库模式：按数据源各开一条连接验各自库里的表")
        void checksPerDatasource() throws Exception {
            // 库名刻意叫 dw / crm：MySQL 方言下 db.table 的第一段要能对上库名，
            // 否则会把存在的表报成不存在 —— 那正是这条测试要防的
            String dwUrl = bizDb("dw", "orders_pd");
            String crmUrl = bizDb("crm", "customers_pd");
            var opened = new java.util.ArrayList<String>();
            admin.setBusinessConnections(name -> {
                opened.add(name);
                try {
                    return java.sql.DriverManager.getConnection(
                            name.equals("dw") ? dwUrl : crmUrl, "sa", "");
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }, name -> "mysql");

            long id = draft("perds", doc("dw.orders_pd", "crm.customers_pd", "crm.gone_pd"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).as("body=%s", r.body()).isEqualTo(422);
            // 明细要指出是 crm 的那张表，不能因为连错了库把 dw.orders_pd 也报成不存在
            assertThat(json(r).get("details").get("missing").toString())
                    .contains("crm.gone_pd").doesNotContain("dw.orders_pd");
            assertThat(opened).containsExactlyInAnyOrder("dw", "crm");
        }

        @Test
        @DisplayName("某个数据源连不上 → 只跳过它，不把它的表报成不存在")
        void unreachableDatasourceOnlySkipsThatOne() throws Exception {
            String dwUrl = bizDb("dw", "orders_half");
            admin.setBusinessConnections(name -> {
                if (name.equals("crm")) {
                    throw new IllegalStateException("连接被拒绝");
                }
                try {
                    return java.sql.DriverManager.getConnection(dwUrl, "sa", "");
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }, name -> "mysql");

            long id = draft("half", doc("dw.orders_half", "crm.customers_half"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).as("查不出不等于表不存在：%s", r.body()).isEqualTo(200);
            var tc = json(r).get("tableCheck");
            assertThat(tc.get("skipped").asBoolean()).isTrue();
            assertThat(tc.get("reason").asText()).contains("crm");
        }

        /**
         * 造一个 H2 库，在里面建一个与数据源同名的 schema，表放在该 schema 下。
         *
         * <p>为什么要建 schema：{@code dw.orders} 在 MySQL 方言下被解释成
         * 「库 dw 里的表 orders」，而 {@code TableExistenceCheck} 拿第一段去比
         * {@code table_schema}。H2 的默认 schema 是 {@code PUBLIC}，
         * 不建同名 schema 的话，这条测试验的就不是那条路径了。
         */
        private String bizDb(String name, String... tables) throws Exception {
            String url = "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;MODE=MySQL";
            try (var c = java.sql.DriverManager.getConnection(url, "sa", "");
                 var st = c.createStatement()) {
                st.execute("CREATE SCHEMA IF NOT EXISTS " + name);
                for (String t : tables) {
                    st.execute("CREATE TABLE IF NOT EXISTS " + name + "." + t
                            + " (id INT PRIMARY KEY)");
                }
            }
            return url;
        }

        /** 带层级 + 闭包表的模型。库名 {@code dw} 对上 H2 里的同名 schema。 */
        private String closureDoc(String closureTable) {
            return String.join("\n", java.util.List.of(
                    "version: \"0.3.0.dev0\"",
                    "name: t",
                    "datasets:",
                    "  - name: depts",
                    "    source: dw.depts",
                    "    primary_key: [dept_id]",
                    "    fields:",
                    "      - name: dept_id",
                    "        expression: {sql: dept_id}",
                    "      - name: parent_id",
                    "        expression: {sql: parent_id}",
                    "relationships:",
                    "  - name: dept_parent",
                    "    from: depts",
                    "    to: depts",
                    "    from_columns: [parent_id]",
                    "    to_columns: [dept_id]",
                    "    cardinality: MANY_TO_ONE",
                    "    nonportable_extensions:",
                    "      - vendor_name: cairn",
                    "        data:",
                    "          hierarchy: Dept",
                    "          closure: " + closureTable));
        }

        /** 造一个 dw 库：depts 表 + 指定内容（或不存在）的闭包表。 */
        private String closureBizDb(boolean withTable, String rows) throws Exception {
            String url = "jdbc:h2:mem:dw;DB_CLOSE_DELAY=-1;MODE=MySQL";
            try (var c = java.sql.DriverManager.getConnection(url, "sa", "");
                 var st = c.createStatement()) {
                st.execute("CREATE SCHEMA IF NOT EXISTS dw");
                st.execute("CREATE TABLE IF NOT EXISTS dw.depts "
                        + "(dept_id VARCHAR(16) PRIMARY KEY, parent_id VARCHAR(16))");
                // MERGE：同一个 H2 库名在多个用例间复用，重复插入不该炸
                st.execute("MERGE INTO dw.depts KEY (dept_id) VALUES "
                        + "('d1', NULL), ('d2', 'd1')");
                st.execute("DROP TABLE IF EXISTS dw.dept_closure");
                if (withTable) {
                    st.execute("CREATE TABLE dw.dept_closure "
                            + "(ancestor VARCHAR(16), descendant VARCHAR(16))");
                    st.execute("INSERT INTO dw.dept_closure VALUES " + rows);
                }
            }
            urlByAlias = url;
            return url;
        }

        private String urlByAlias;

        private void useDw() {
            admin.setBusinessConnections(name -> {
                try {
                    return java.sql.DriverManager.getConnection(urlByAlias, "sa", "");
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }, name -> "mysql");
        }

        @Test
        @DisplayName("闭包表缺自反行 → 发布被拒（422 closure_table_broken），指明是哪个节点")
        void blocksBrokenClosure() throws Exception {
            closureBizDb(true, "('d1','d1'),('d1','d2')");
            useDw();
            long id = draft("cbad", closureDoc("dw.dept_closure"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).as("body=%s", r.body()).isEqualTo(422);
            var body = json(r);
            assertThat(body.get("code").asText()).isEqualTo("closure_table_broken");
            assertThat(body.get("details").get("problems").toString())
                    .contains("MISSING_REFLEXIVE").contains("d2");
        }

        @Test
        @DisplayName("闭包表不存在 → 同样被拒，而不是让查询去炸")
        void blocksMissingClosureTable() throws Exception {
            closureBizDb(false, "('d1','d1')");
            useDw();
            long id = draft("cmiss", closureDoc("dw.nope_closure"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).isEqualTo(422);
            assertThat(json(r).get("details").get("problems").toString())
                    .contains("MISSING_TABLE");
        }

        @Test
        @DisplayName("闭包表通过时，响应要说清**验到哪一步** —— 不能只报「通过」")
        void closurePassReportsVerifiedScope() throws Exception {
            closureBizDb(true, "('d1','d1'),('d1','d2'),('d2','d2')");
            useDw();
            long id = draft("cok", closureDoc("dw.dept_closure"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).as("body=%s", r.body()).isEqualTo(200);
            var cc = json(r).get("closureCheck");
            assertThat(cc.get("skipped").asBoolean()).isFalse();
            assertThat(cc.get("checkedRelationships").asInt()).isEqualTo(1);
            // 验了哪三项
            assertThat(cc.get("verified").toString())
                    .contains("reflexive_rows").contains("node_coverage");
            // 以及**没验**的是什么 —— 只存直接父子关系的闭包表也能全过这三项
            assertThat(cc.get("unverifiable").asText()).contains("任意深度");
        }

        @Test
        @DisplayName("连库失败 → 跳过，不阻止发布")
        void skipsOnConnectionFailure() throws Exception {
            admin.setTableCheckConnection(() -> {
                throw new java.sql.SQLException("连接被拒绝");
            });
            long id = draft("m4", doc("orders"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(json(r).get("tableCheck").get("skipped").asBoolean()).isTrue();
            assertThat(json(r).get("tableCheck").get("reason").asText())
                    .contains("连接业务库失败");
        }
    }

    @Nested
    @DisplayName("模型表单（结构化读写，ADR-0021）")
    class ModelStructure {

        private static final String DOC = """
                version: "0.3.0.dev0"
                name: sales
                description: 销售
                ai_context:
                  instructions: 零售分析
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [order_id]
                    unique_keys:
                      - [order_id, region]
                    ai_context:
                      synonyms: [order]
                    fields:
                      - name: order_id
                        expression: {sql: order_id}
                        datatype: Integer
                      - name: dept
                        expression: {sql: dept}
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {concept: Dept}
                metrics:
                  - name: revenue
                    expression: {sql: SUM(orders.amount)}
                    ai_context:
                      synonyms: [turnover]
                relationships: []
                """;

        /** 建一个模型草稿，返回版本 id。 */
        private long draft(String name, String doc) throws Exception {
            post("/api/v1/models", "{\"name\":\"" + name + "\",\"description\":\"d\"}");
            var created = post("/api/v1/models/" + name + "/versions",
                    JSON.createObjectNode().put("doc",
                            "version: \"0.3.0.dev0\"\nname: " + name
                                    + "\ndatasets:\n  - name: seed\n    source: dw.seed\n"
                                    + "    primary_key: [id]\n    fields:\n      - name: id\n"
                                    + "        expression: {sql: id}\n").toString());
            long id = json(created).get("id").asLong();
            int rev = json(created).get("rev").asInt();
            put("/api/v1/versions/" + id,
                    JSON.createObjectNode().put("doc", doc).put("rev", rev).toString());
            return id;
        }

        private int revOf(long id) throws Exception {
            return json(get("/api/v1/versions/" + id)).get("rev").asInt();
        }

        @Test
        @DisplayName("GET structure 返回数据集 / 字段 / 指标 / 关系")
        void readsStructure() throws Exception {
            long id = draft("s1", DOC);

            var body = json(get("/api/v1/versions/" + id + "/structure"));

            assertThat(body.get("name").asText()).isEqualTo("sales");
            var ds = body.get("datasets").get(0);
            assertThat(ds.get("name").asText()).isEqualTo("orders");
            assertThat(ds.get("primaryKey").toString()).contains("order_id");
            assertThat(ds.get("fields")).hasSize(2);
            assertThat(ds.get("fields").get(1).get("concept").asText()).isEqualTo("Dept");
            assertThat(body.get("metrics").get(0).get("name").asText()).isEqualTo("revenue");
            // 未知字段要能看见
            assertThat(body.get("unsupported").toString()).contains("ai_context");
        }

        @Test
        @DisplayName("POST structure 返回 doc 但不保存，概念归属与 ai_context 都在")
        void postsWithoutSaving() throws Exception {
            long id = draft("s2", DOC);
            var s = json(get("/api/v1/versions/" + id + "/structure"));
            // 改字段说明
            ((tools.jackson.databind.node.ObjectNode)
                    s.get("datasets").get(0).get("fields").get(0)).put("description", "订单号");

            var bodyObj = JSON.createObjectNode().put("rev", revOf(id));
            bodyObj.set("datasets", s.get("datasets"));
            bodyObj.set("name", s.get("name"));
            var resp = post("/api/v1/versions/" + id + "/structure", bodyObj.toString());

            assertThat(resp.statusCode()).as("body=%s", resp.body()).isEqualTo(200);
            String doc = json(resp).get("doc").asText();
            assertThat(doc).contains("订单号");
            // 保真三连
            // 不依赖引号形式（"Dept" 与 Dept 都是合法 YAML）
            assertThat(doc).contains("nonportable_extensions");
            assertThat(doc).containsPattern("concept:\\s*\"?Dept\"?");
            assertThat(doc).contains("ai_context").contains("turnover");
            assertThat(doc).contains("unique_keys");
            // 库里没变
            assertThat(json(get("/api/v1/versions/" + id)).get("doc").asText())
                    .doesNotContain("订单号");
        }

        @Test
        @DisplayName("乐观锁 409")
        void conflict() throws Exception {
            long id = draft("s3", DOC);

            var resp = post("/api/v1/versions/" + id + "/structure",
                    "{\"rev\":999,\"name\":\"x\",\"datasets\":[]}");

            assertThat(resp.statusCode()).isEqualTo(409);
        }

        @Test
        @DisplayName("已发布版本拒绝表单写入")
        void publishedRejected() throws Exception {
            long id = draft("s4", DOC);
            int rev = revOf(id);
            post("/api/v1/versions/" + id + "/publish", null);

            var resp = post("/api/v1/versions/" + id + "/structure",
                    JSON.createObjectNode().put("rev", rev).put("name", "x")
                            .set("datasets", new ObjectMapper().createArrayNode()).toString());

            assertThat(resp.statusCode()).isEqualTo(409);
            assertThat(json(resp).get("code").asText()).isEqualTo("not_draft");
        }

        @Test
        @DisplayName("字段重名 → 400，不产出坏文档")
        void rejectsDuplicateFields() throws Exception {
            long id = draft("s5", DOC);
            var s = json(get("/api/v1/versions/" + id + "/structure"));
            // 把第二个字段改成与第一个同名
            ((tools.jackson.databind.node.ObjectNode)
                    s.get("datasets").get(0).get("fields").get(1)).put("name", "order_id");

            var bodyObj = JSON.createObjectNode().put("rev", revOf(id));
            bodyObj.set("datasets", s.get("datasets"));
            bodyObj.set("name", s.get("name"));
            var resp = post("/api/v1/versions/" + id + "/structure", bodyObj.toString());

            assertThat(resp.statusCode()).isEqualTo(400);
            assertThat(json(resp).get("message").asText()).contains("重名");
        }

        @Test
        @DisplayName("关系指向不存在的表 → 200 + problem，用户能看到自己的编辑")
        void danglingRelationshipReturnsProblem() throws Exception {
            long id = draft("s6", DOC);
            var s = json(get("/api/v1/versions/" + id + "/structure"));
            // 加一个指向 ghost 表的关系
            var rels = new ObjectMapper().createArrayNode();
            var r = rels.addObject();
            r.put("name", "bad").put("from", "orders").put("to", "ghost");
            r.putArray("fromColumns").add("order_id");
            r.putArray("toColumns").add("id");

            var bodyObj = JSON.createObjectNode().put("rev", revOf(id));
            bodyObj.set("datasets", s.get("datasets"));
            bodyObj.set("relationships", rels);
            bodyObj.set("name", s.get("name"));
            var resp = post("/api/v1/versions/" + id + "/structure", bodyObj.toString());

            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(json(resp).get("problem").asText()).contains("ghost");
        }
    }

    @Nested
    @DisplayName("本体端点")
    class Ontology {

        private static final String ONTOLOGY = """
                ontology:
                  - {concept: Dept, type: EntityType}
                  - {concept: TechDept, type: EntityType, extends: [Dept]}
                """;

        @Test
        @DisplayName("**新建本体立刻有一个草稿** —— 否则详情页打开是空的，什么都编辑不了")
        void createIncludesDraft() throws Exception {
            // 真 bug：只建本体行时，列表里能看到，点「打开」后没有任何版本 ——
            // 不能编辑、不能发布，只能再点一次「新草稿」。
            var created = post("/api/v1/ontologies",
                    "{\"name\":\"org\",\"description\":\"组织结构\"}");

            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(json(created).get("draftId").asLong())
                    .as("响应里要直接给出草稿 id，界面才能打开它")
                    .isPositive();

            var versions = json(get("/api/v1/ontologies/org/versions"));
            assertThat(versions.get("versions")).hasSize(1);
            assertThat(versions.get("versions").get(0).get("status").asText())
                    .isEqualTo("DRAFT");
        }

        @Test
        @DisplayName("描述里有冒号或 # 也不把初始草稿写坏")
        void descriptionWithYamlMetaCharsSurvives() throws Exception {
            // 直接拼 YAML 时「描述: 含冒号 #1」会被解析成嵌套键或注释，
            // 于是「新建成功，打开却解析失败」。
            post("/api/v1/ontologies",
                    "{\"name\":\"org2\",\"description\":\"UI 走查: 含冒号 #1\"}");

            var versions = json(get("/api/v1/ontologies/org2/versions"));
            long id = versions.get("versions").get(0).get("id").asLong();
            var v = json(get("/api/v1/ontology-versions/" + id));

            assertThat(v.get("doc").asText()).contains("含冒号 #1");
        }

        @Test
        @DisplayName("建本体 → 建草稿 → 发布 → 概念树可查")
        void flow() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"org\",\"description\":\"t\"}");

            String seed = "ontology:\n  - {concept: Root, type: EntityType}\n";
            var seedBody = JSON.createObjectNode().put("doc", seed);
            var draft = post("/api/v1/ontologies/org/versions", seedBody.toString());
            assertThat(draft.statusCode()).as("建本体草稿失败：%s", draft.body()).isEqualTo(201);
            long id = json(draft).get("id").asLong();
            int rev = json(draft).get("rev").asInt();

            var body = JSON.createObjectNode().put("doc", ONTOLOGY).put("rev", rev);
            assertThat(put("/api/v1/ontology-versions/" + id, body.toString()).statusCode())
                    .isEqualTo(200);

            assertThat(post("/api/v1/ontology-versions/" + id + "/publish", null).statusCode())
                    .isEqualTo(200);

            var concepts = get("/api/v1/concepts");
            assertThat(concepts.statusCode()).isEqualTo(200);
            assertThat(concepts.body()).contains("TechDept");
        }

        @Test
        @DisplayName("循环的 extends 被拒绝，不会死循环")
        void cycleRejected() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"cyc\",\"description\":\"t\"}");
            String seed = "ontology:\n  - {concept: Root, type: EntityType}\n";
            var seedBody = JSON.createObjectNode().put("doc", seed);
            long id = json(post("/api/v1/ontologies/cyc/versions", seedBody.toString()))
                    .get("id").asLong();

            String cyclic = """
                    ontology:
                      - {concept: A, type: EntityType, extends: [B]}
                      - {concept: B, type: EntityType, extends: [A]}
                    """;
            // 草稿已有种子内容，rev 不是 0 —— 从刚建好的草稿里读
            int seedRev = json(get("/api/v1/ontology-versions/" + id)).get("rev").asInt();
            var body = JSON.createObjectNode().put("doc", cyclic).put("rev", seedRev);
            var r = put("/api/v1/ontology-versions/" + id, body.toString());

            assertThat(r.statusCode()).isGreaterThanOrEqualTo(400);
        }

        /** 建本体 + 发布一个含单个概念的本体。 */
        private long publishNamed(String name, String concept) throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"" + name + "\",\"description\":\"d\"}");
            String seed = "ontology:\n  - {concept: Root, type: EntityType}\n";
            var created = post("/api/v1/ontologies/" + name + "/versions",
                    JSON.createObjectNode().put("doc", seed).toString());
            long id = json(created).get("id").asLong();
            int rev = json(created).get("rev").asInt();
            String doc = "ontology:\n  - {concept: " + concept + ", type: EntityType}\n";
            put("/api/v1/ontology-versions/" + id,
                    JSON.createObjectNode().put("doc", doc).put("rev", rev).toString());
            post("/api/v1/ontology-versions/" + id + "/publish", null);
            return id;
        }

        @Test
        @DisplayName("列表标出生效本体 —— 多个都能发布，但只一个生效")
        void marksActiveOntology() throws Exception {
            publishNamed("alpha", "Dept");
            // 间隔一秒，保证 published_at 不同
            Thread.sleep(1100);
            publishNamed("beta", "Team");

            var body = json(get("/api/v1/ontologies"));

            assertThat(body.get("activeOntologyName").asText()).isEqualTo("beta");
            for (var o : body.get("ontologies")) {
                String name = o.get("name").asText();
                assertThat(o.get("published").asBoolean()).as("%s 应已发布", name).isTrue();
                assertThat(o.get("active").asBoolean())
                        .as("%s 的生效标记", name)
                        .isEqualTo(name.equals("beta"));
            }
        }

        @Test
        @DisplayName("没有已发布本体时不标任何生效")
        void nothingActive() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"draftonly\",\"description\":\"d\"}");

            var body = json(get("/api/v1/ontologies"));

            assertThat(body.get("activeOntologyId").isNull()).isTrue();
            for (var o : body.get("ontologies")) {
                assertThat(o.get("active").asBoolean()).isFalse();
            }
        }

        // ── 结构化读写（表单模式，ADR-0021）──

        /** 取版本当前的 rev —— 建草稿时写入了种子，rev 不是 0。 */
        private int revOf(long id) throws Exception {
            return json(get("/api/v1/ontology-versions/" + id)).get("rev").asInt();
        }

        /** 建一个带未知字段的本体草稿，返回版本 id。 */
        private long draftWith(String name, String doc) throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"" + name + "\",\"description\":\"d\"}");
            var created = post("/api/v1/ontologies/" + name + "/versions",
                    JSON.createObjectNode().put("doc", doc).toString());
            return json(created).get("id").asLong();
        }

        @Test
        @DisplayName("GET structure 返回概念列表，并列出表单不支持编辑的字段")
        void readsStructure() throws Exception {
            long id = draftWith("s1", """
                    name: s1
                    ai_context:
                      owner: data-team
                    ontology:
                      - concept: Dept
                        type: EntityType
                        identify_by: [dept_code]
                        description: 部门
                      - concept: TechDept
                        type: EntityType
                        extends: [Dept]
                    """);

            var body = json(get("/api/v1/ontology-versions/" + id + "/structure"));

            assertThat(body.get("concepts")).hasSize(2);
            assertThat(body.get("concepts").get(0).get("concept").asText()).isEqualTo("Dept");
            assertThat(body.get("concepts").get(1).get("extends").toString()).contains("Dept");
            // 用户要能知道哪些字段得去 YAML 改
            assertThat(body.get("unsupported").toString())
                    .contains("ai_context")
                    .contains("identify_by");
        }

        @Test
        @DisplayName("POST structure 返回改好的 doc，**不保存**")
        void structureDoesNotSave() throws Exception {
            long id = draftWith("s2", """
                    name: s2
                    ontology:
                      - concept: Dept
                        type: EntityType
                        identify_by: [dept_code]
                    """);
            int rev = json(get("/api/v1/ontology-versions/" + id)).get("rev").asInt();

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":%d,"concepts":[
                      {"concept":"Dept","type":"EntityType","description":"部门"},
                      {"concept":"RndDept","type":"EntityType","extends":["Dept"]}
                    ]}
                    """.formatted(rev));

            assertThat(resp.statusCode()).as("body=%s", resp.body()).isEqualTo(200);
            String doc = json(resp).get("doc").asText();
            assertThat(doc).contains("RndDept");
            // 保真：未知字段还在
            assertThat(doc).contains("identify_by");

            // 关键：库里没变
            String stored = json(get("/api/v1/ontology-versions/" + id)).get("doc").asText();
            assertThat(stored).doesNotContain("RndDept");
        }

        @Test
        @DisplayName("乐观锁：rev 不对返回 409")
        void structureConflict() throws Exception {
            long id = draftWith("s3", "name: s3\nontology:\n  - {concept: A, type: EntityType}\n");

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":999,"concepts":[{"concept":"B","type":"EntityType"}]}
                    """);

            assertThat(resp.statusCode()).isEqualTo(409);
            assertThat(json(resp).get("code").asText()).isEqualTo("conflict");
        }

        @Test
        @DisplayName("已发布版本不能用表单改 —— 返回 409 而不是悄悄改")
        void structureOnPublishedRejected() throws Exception {
            long id = draftWith("s4", "name: s4\nontology:\n  - {concept: A, type: EntityType}\n");
            int rev = revOf(id);
            post("/api/v1/ontology-versions/" + id + "/publish", null);

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":%d,"concepts":[{"concept":"B","type":"EntityType"}]}
                    """.formatted(rev));

            assertThat(resp.statusCode()).isEqualTo(409);
            assertThat(json(resp).get("code").asText()).isEqualTo("not_draft");
        }

        @Test
        @DisplayName("概念重名被拒绝 —— 不能产出自己解析不了的文档")
        void structureRejectsDuplicate() throws Exception {
            long id = draftWith("s5", "name: s5\nontology:\n  - {concept: A, type: EntityType}\n");

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":%d,"concepts":[
                      {"concept":"A","type":"EntityType"},
                      {"concept":"A","type":"EntityType"}
                    ]}
                    """.formatted(revOf(id)));

            assertThat(resp.statusCode()).as("body=%s", resp.body()).isEqualTo(400);
            assertThat(json(resp).get("message").asText()).contains("重名");
        }

        @Test
        @DisplayName("概念名留空 → 400，生成阶段就拒绝 —— 那会产出坏文档")
        void structureRejectsBlankName() throws Exception {
            long id = draftWith("s6", "name: s6\nontology:\n  - {concept: A, type: EntityType}\n");

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":%d,"concepts":[{"concept":"  ","type":"EntityType"}]}
                    """.formatted(revOf(id)));

            assertThat(resp.statusCode()).isEqualTo(400);
        }

        @Test
        @DisplayName("父概念还不存在 → 200 但带 problem，用户能看到自己的编辑再修")
        void danglingParentReturnsDocWithProblem() throws Exception {
            // 用户在表单里先写了 A extends B，还没建 B。
            // 直接 400 会让他看不到刚改的东西，只能重来。
            long id = draftWith("s7", "name: s7\nontology:\n  - {concept: A, type: EntityType}\n");

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":%d,"concepts":[{"concept":"A","type":"EntityType","extends":["B"]}]}
                    """.formatted(revOf(id)));

            assertThat(resp.statusCode()).isEqualTo(200);
            var body = json(resp);
            assertThat(body.get("doc").asText()).contains("extends");
            assertThat(body.get("problem").asText()).contains("不存在");

            // 但这样的文档**不能保存** —— 坏文档进不了库
            var save = put("/api/v1/ontology-versions/" + id,
                    JSON.createObjectNode().put("doc", body.get("doc").asText())
                            .put("rev", revOf(id)).toString());
            assertThat(save.statusCode()).isGreaterThanOrEqualTo(400);
        }

        @Test
        @DisplayName("成环同样：返回 doc + problem，保存被拒")
        void cycleReturnsDocWithProblem() throws Exception {
            long id = draftWith("s8", "name: s8\nontology:\n  - {concept: A, type: EntityType}\n");

            var resp = post("/api/v1/ontology-versions/" + id + "/structure", """
                    {"rev":%d,"concepts":[
                      {"concept":"A","type":"EntityType","extends":["B"]},
                      {"concept":"B","type":"EntityType","extends":["A"]}
                    ]}
                    """.formatted(revOf(id)));

            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(json(resp).get("problem").asText()).contains("环");

            var save = put("/api/v1/ontology-versions/" + id,
                    JSON.createObjectNode().put("doc", json(resp).get("doc").asText())
                            .put("rev", revOf(id)).toString());
            assertThat(save.statusCode()).isGreaterThanOrEqualTo(400);
        }
    }

    @Nested
    @DisplayName("概念归属：发布校验与引用计数")
    class ConceptGuards {

        /** 先发布一个本体：Dept（有子类型 TechDept）。 */
        private void publishOntology() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"org\",\"description\":\"t\"}");
            String seed = "ontology:\n  - {concept: Root, type: EntityType}\n";
            var seedBody = JSON.createObjectNode().put("doc", seed);
            var draft = post("/api/v1/ontologies/org/versions", seedBody.toString());
            long id = json(draft).get("id").asLong();
            int rev = json(draft).get("rev").asInt();

            String doc = """
                    ontology:
                      - {concept: Dept, type: EntityType}
                      - {concept: TechDept, type: EntityType, extends: [Dept]}
                    """;
            var body = JSON.createObjectNode().put("doc", doc).put("rev", rev);
            put("/api/v1/ontology-versions/" + id, body.toString()).statusCode();
            post("/api/v1/ontology-versions/" + id + "/publish", null);
        }

        /** 建一个模型草稿，内容给定。返回版本 id。 */
        private long draftWith(String modelName, String doc) throws Exception {
            post("/api/v1/models", "{\"name\":\"" + modelName + "\",\"description\":\"t\"}");
            var seed = JSON.createObjectNode().put("doc", """
                    version: "0.3.0.dev0"
                    name: %s
                    datasets:
                      - name: seed
                        source: dw.seed
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                    """.formatted(modelName));
            var created = post("/api/v1/models/" + modelName + "/versions", seed.toString());
            long id = json(created).get("id").asLong();
            int rev = json(created).get("rev").asInt();

            var body = JSON.createObjectNode().put("doc", doc).put("rev", rev);
            var r = put("/api/v1/versions/" + id, body.toString());
            assertThat(r.statusCode()).as("草稿写入失败：%s", r.body()).isEqualTo(200);
            return id;
        }

        private static String modelWithConcept(String concept) {
            return """
                    version: "0.3.0.dev0"
                    name: m
                    datasets:
                      - name: orders
                        source: dw.orders
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: dept
                            expression: {sql: dept}
                            nonportable_extensions:
                              - vendor_name: cairn
                                data: {concept: %s}
                    """.formatted(concept);
        }

        @Test
        @DisplayName("概念归属指向本体里不存在的概念 → 发布被拒（422）")
        void publishBlockedByDanglingConcept() throws Exception {
            publishOntology();
            long id = draftWith("bad", modelWithConcept("TypoDept"));

            var r = post("/api/v1/versions/" + id + "/publish", null);

            assertThat(r.statusCode()).isEqualTo(422);
            var body = json(r);
            assertThat(body.get("code").asText()).isEqualTo("dangling_concept");
            assertThat(body.get("details").get("fields").toString()).contains("orders.dept");
            assertThat(body.get("details").get("fields").toString()).contains("TypoDept");
        }

        @Test
        @DisplayName("概念对得上 → 发布成功")
        void publishPassesWithKnownConcept() throws Exception {
            publishOntology();
            long id = draftWith("ok", modelWithConcept("Dept"));

            assertThat(post("/api/v1/versions/" + id + "/publish", null).statusCode())
                    .isEqualTo(200);
        }

        @Test
        @DisplayName("没有本体时不拦 —— 模型可以不用本体")
        void noOntologyDoesNotBlock() throws Exception {
            long id = draftWith("nobody", modelWithConcept("WhateverConcept"));

            assertThat(post("/api/v1/versions/" + id + "/publish", null).statusCode())
                    .isEqualTo(200);
        }

        /**
         * 三个状态必须给出**一致**的结论：
         *
         * <ol>
         *   <li>从未发布本体 → 不检查（模型可以不用本体）</li>
         *   <li>已发布空本体 → 检查（启用了本体，声明概念就是悬空）</li>
         *   <li>已发布有概念的本体 → 检查</li>
         * </ol>
         *
         * <p>早先用「概念集是否为空」兼表前两者，导致发布放行、体检报错。
         * 这组测试钉住「发布」与「体检」两处口径一致。
         */
        @Nested
        @DisplayName("本体三状态：发布与体检口径一致")
        class OntologyStates {

            /** 发布一个概念集为空的本体。 */
            private void publishEmptyOntology() throws Exception {
                post("/api/v1/ontologies", "{\"name\":\"empty\",\"description\":\"t\"}");
                String seed = "ontology: []\n";
                var seedBody = JSON.createObjectNode().put("doc", seed);
                var draft = post("/api/v1/ontologies/empty/versions", seedBody.toString());
                long id = json(draft).get("id").asLong();
                int rev = json(draft).get("rev").asInt();
                // 发布它 —— 内容就是空
                var body = JSON.createObjectNode().put("doc", seed).put("rev", rev);
                put("/api/v1/ontology-versions/" + id, body.toString());
                var r = post("/api/v1/ontology-versions/" + id + "/publish", null);
                assertThat(r.statusCode()).as("发布空本体失败：%s", r.body()).isEqualTo(200);
            }

            @Test
            @DisplayName("① 从未发布本体：发布放行，体检不报概念问题")
            void neverPublished() throws Exception {
                long id = draftWith("s1", modelWithConcept("AnyConcept"));

                var lint = json(post("/api/v1/versions/" + id + "/lint", null));
                assertThat(lint.get("ok").asBoolean())
                        .as("没有本体时不该因为声明了概念就报错")
                        .isTrue();

                assertThat(post("/api/v1/versions/" + id + "/publish", null).statusCode())
                        .isEqualTo(200);
            }

            @Test
            @DisplayName("② 已发布空本体：发布被拒，体检也报 —— 两处口径一致")
            void publishedButEmpty() throws Exception {
                publishEmptyOntology();
                long id = draftWith("s2", modelWithConcept("AnyConcept"));

                var lint = json(post("/api/v1/versions/" + id + "/lint", null));

                var publish = post("/api/v1/versions/" + id + "/publish", null);

                // 关键：两者必须同结论。之前发布放行、体检报错，用户无所适从。
                assertThat(lint.get("ok").asBoolean())
                        .as("体检必须报（本体已启用但没有这个概念）")
                        .isFalse();
                assertThat(publish.statusCode())
                        .as("发布也必须拒 —— 与体检口径一致")
                        .isEqualTo(422);
            }

            @Test
            @DisplayName("③ 已发布有概念的本体：概念对得上就放行、体检通过")
            void publishedWithConcepts() throws Exception {
                publishOntology();
                long id = draftWith("s3", modelWithConcept("Dept"));

                var lint = json(post("/api/v1/versions/" + id + "/lint", null));

                assertThat(lint.get("ok").asBoolean()).isTrue();
                assertThat(post("/api/v1/versions/" + id + "/publish", null).statusCode())
                        .isEqualTo(200);
            }
        }

        @Test
        @DisplayName("概念端点带引用计数：Dept 被一个已发布模型字段引用")
        void conceptCounts() throws Exception {
            publishOntology();
            long id = draftWith("refs", modelWithConcept("Dept"));
            post("/api/v1/versions/" + id + "/publish", null);

            var r = get("/api/v1/concepts");
            var concepts = json(r).get("concepts");
            JsonNode dept = null;
            for (var c : concepts) {
                if ("Dept".equals(c.get("concept").asText())) {
                    dept = c;
                }
            }

            assertThat(dept).isNotNull();
            assertThat(dept.get("refCount").asInt()).isEqualTo(1);
            assertThat(dept.get("refs").toString()).contains("orders.dept");
            assertThat(json(r).get("danglingRefCount").asInt()).isZero();
        }

        @Test
        @DisplayName("草稿里的归属不计入引用数 —— 它还没生效")
        void draftsDoNotCount() throws Exception {
            publishOntology();
            draftWith("draftonly", modelWithConcept("Dept"));

            var concepts = json(get("/api/v1/concepts")).get("concepts");
            JsonNode dept = null;
            for (var c : concepts) {
                if ("Dept".equals(c.get("concept").asText())) {
                    dept = c;
                }
            }

            assertThat(dept.get("refCount").asInt()).isZero();
        }
    }

    @Nested
    @DisplayName("悬空可见性：本体发布影响面与逐字段明细")
    class DanglingVisibility {

        /** 发布一个只含 Dept / TechDept 的本体。 */
        private void publishFullOntology() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"org\",\"description\":\"t\"}");
            String seed = "ontology:\n  - {concept: Root, type: EntityType}\n";
            var draft = post("/api/v1/ontologies/org/versions",
                    JSON.createObjectNode().put("doc", seed).toString());
            long id = json(draft).get("id").asLong();
            int rev = json(draft).get("rev").asInt();
            String doc = """
                    ontology:
                      - {concept: Dept, type: EntityType}
                      - {concept: TechDept, type: EntityType, extends: [Dept]}
                    """;
            put("/api/v1/ontology-versions/" + id,
                    JSON.createObjectNode().put("doc", doc).put("rev", rev).toString());
            post("/api/v1/ontology-versions/" + id + "/publish", null);
        }

        /** 发布一个新版本的本体（只剩 Dept，删掉 TechDept）。 */
        private HttpResponse<String> publishOntologyWithoutTechDept() throws Exception {
            post("/api/v1/ontologies", "{\"name\":\"org2\",\"description\":\"t\"}");
            String seed = "ontology:\n  - {concept: Dept, type: EntityType}\n";
            var draft = post("/api/v1/ontologies/org2/versions",
                    JSON.createObjectNode().put("doc", seed).toString());
            long id = json(draft).get("id").asLong();
            int rev = json(draft).get("rev").asInt();
            String doc = """
                    ontology:
                      - {concept: Dept, type: EntityType}
                    """;
            put("/api/v1/ontology-versions/" + id,
                    JSON.createObjectNode().put("doc", doc).put("rev", rev).toString());
            // 直接发布一个不含 TechDept 的本体 —— 已发布模型里有字段挂 TechDept
            return post("/api/v1/ontology-versions/" + id + "/publish", null);
        }

        private String modelWithConcept(String name, String concept) {
            return """
                    version: "0.3.0.dev0"
                    name: %s
                    datasets:
                      - name: orders
                        source: dw.orders
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: team
                            expression: {sql: team}
                            nonportable_extensions:
                              - vendor_name: cairn
                                data: {concept: %s}
                    """.formatted(name, concept);
        }

        /** 建并发布一个模型。返回版本 id。 */
        private long publishModel(String modelName, String doc) throws Exception {
            post("/api/v1/models", "{\"name\":\"" + modelName + "\",\"description\":\"t\"}");
            var seed = JSON.createObjectNode().put("doc", """
                    version: "0.3.0.dev0"
                    name: %s
                    datasets:
                      - name: seed
                        source: dw.seed
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                    """.formatted(modelName));
            var created = post("/api/v1/models/" + modelName + "/versions", seed.toString());
            long id = json(created).get("id").asLong();
            int rev = json(created).get("rev").asInt();
            put("/api/v1/versions/" + id,
                    JSON.createObjectNode().put("doc", doc).put("rev", rev).toString());
            return id;
        }

        @Test
        @DisplayName("本体发布返回影响面，但**不拦截**发布（200）")
        void ontologyPublishReportsImpactWithoutBlocking() throws Exception {
            publishFullOntology();
            // 模型引用 TechDept —— 发布时 TechDept 还存在，所以能发
            long mid = publishModel("uses_tech", modelWithConcept("uses_tech", "TechDept"));
            assertThat(post("/api/v1/versions/" + mid + "/publish", null).statusCode())
                    .isEqualTo(200);

            // 新本体删掉 TechDept
            var r = publishOntologyWithoutTechDept();

            // 关键：**200 而不是 4xx** —— 本体侧只报告，不卡发布
            assertThat(r.statusCode()).isEqualTo(200);
            var body = json(r);
            assertThat(body.get("affectedFieldCount").asInt()).isEqualTo(1);
            assertThat(body.get("affectedModels").toString()).contains("uses_tech");
            assertThat(body.get("warning").asText()).contains("悬空");
        }

        @Test
        @DisplayName("影响面为空时没有 warning")
        void noImpactNoWarning() throws Exception {
            publishFullOntology();

            var r = publishOntologyWithoutTechDept();

            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(json(r).get("affectedFieldCount").asInt()).isZero();
            assertThat(json(r).has("warning")).isFalse();
        }

        @Test
        @DisplayName("/api/v1/concepts 给出逐字段明细，不只数量")
        void conceptsEndpointListsDanglingFields() throws Exception {
            publishFullOntology();
            long mid = publishModel("uses_tech", modelWithConcept("uses_tech", "TechDept"));
            post("/api/v1/versions/" + mid + "/publish", null);
            publishOntologyWithoutTechDept();

            var body = json(get("/api/v1/concepts"));

            assertThat(body.get("danglingRefCount").asInt()).isEqualTo(1);
            var d = body.get("dangling").get(0);
            assertThat(d.get("model").asText()).isEqualTo("uses_tech");
            assertThat(d.get("dataset").asText()).isEqualTo("orders");
            assertThat(d.get("field").asText()).isEqualTo("team");
            assertThat(d.get("concept").asText()).isEqualTo("TechDept");
        }

        @Test
        @DisplayName("草稿不受影响面影响 —— 它还没生效")
        void draftsDoNotAffectImpact() throws Exception {
            publishFullOntology();
            long mid = publishModel("only_draft", modelWithConcept("only_draft", "TechDept"));
            // 不发布，只留草稿

            var r = publishOntologyWithoutTechDept();

            assertThat(json(r).get("affectedFieldCount").asInt()).isZero();
        }

        @Test
        @DisplayName("发布前能预览影响面 —— 不用真的发布就知道后果")
        void impactPreviewWithoutPublishing() throws Exception {
            publishFullOntology();
            long mid = publishModel("uses_tech", modelWithConcept("uses_tech", "TechDept"));
            post("/api/v1/versions/" + mid + "/publish", null);

            // 建一个删掉 TechDept 的草稿，但**不发布**
            post("/api/v1/ontologies", "{\"name\":\"preview\",\"description\":\"t\"}");
            String seed = "ontology:\n  - {concept: Dept, type: EntityType}\n";
            var draft = post("/api/v1/ontologies/preview/versions",
                    JSON.createObjectNode().put("doc", seed).toString());
            long vid = json(draft).get("id").asLong();

            var r = get("/api/v1/ontology-versions/" + vid + "/impact");

            assertThat(r.statusCode()).isEqualTo(200);
            var body = json(r);
            assertThat(body.get("available").asBoolean()).isTrue();
            assertThat(body.get("affectedFieldCount").asInt()).isEqualTo(1);
            assertThat(body.get("affectedModels").toString()).contains("uses_tech");

            // 关键：预览不影响生效本体
            var concepts = json(get("/api/v1/concepts"));
            assertThat(concepts.get("danglingRefCount").asInt())
                    .as("预览不能改变现状")
                    .isZero();
        }

        @Test
        @DisplayName("本体未启用时预览说「无法分析」，不说「没影响」")
        void impactWhenOntologyNotEnabled() throws Exception {
            // 先建一个本体草稿，但不确定有没有已发布本体
            post("/api/v1/ontologies", "{\"name\":\"never\",\"description\":\"t\"}");
            String seed = "ontology:\n  - {concept: Dept, type: EntityType}\n";
            var draft = post("/api/v1/ontologies/never/versions",
                    JSON.createObjectNode().put("doc", seed).toString());
            long vid = json(draft).get("id").asLong();

            var body = json(get("/api/v1/ontology-versions/" + vid + "/impact"));

            // 前提：这个测试类里没有发布过本体（每个用例独立 H2）
            assertThat(body.get("available").asBoolean()).isFalse();
            assertThat(body.get("reason").asText()).isNotBlank();
        }

        @Test
        @DisplayName("不存在的本体版本 → 404")
        void impactUnknownVersion() throws Exception {
            assertThat(get("/api/v1/ontology-versions/99999/impact").statusCode())
                    .isEqualTo(404);
        }

        @Test
        @DisplayName("发布不是 GET —— 用 GET 打 publish 返回 405，不执行")
        void publishRequiresPost() throws Exception {
            publishFullOntology();
            post("/api/v1/ontologies", "{\"name\":\"g\",\"description\":\"t\"}");
            var draft = post("/api/v1/ontologies/g/versions",
                    JSON.createObjectNode().put("doc",
                            "ontology:\n  - {concept: Dept, type: EntityType}\n").toString());
            long vid = json(draft).get("id").asLong();

            assertThat(get("/api/v1/ontology-versions/" + vid + "/publish").statusCode())
                    .isEqualTo(405);
        }
    }
    @Nested
    @DisplayName("血缘：指标读什么、字段被谁读")
    class LineageEndpoints {

        private static final String LINEAGE_MODEL = """
                version: "0.3.0.dev0"
                name: lin
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [order_id]
                    fields:
                      - name: order_id
                        expression: {sql: order_id}
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                        description: 订单总额
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                        description: 营收
                  - name: customers
                    source: dw.customers
                    primary_key: [customer_id]
                    fields:
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: region
                        expression: {sql: region}
                        datatype: String
                relationships:
                  - name: orders_to_customers
                    from: orders
                    to: customers
                    from_columns: [customer_id]
                    to_columns: [customer_id]
                    cardinality: MANY_TO_ONE
                """;

        /** 建一个内容为 LINEAGE_MODEL 的草稿，返回版本 id。 */
        private long lineageDraft() throws Exception {
            var created = post("/api/v1/models",
                    "{\"name\":\"lin\",\"description\":\"t\"}");
            assertThat(created.statusCode()).isEqualTo(201);
            var seed = JSON.createObjectNode().put("doc", LINEAGE_MODEL);
            var r = post("/api/v1/models/lin/versions", seed.toString());
            assertThat(r.statusCode()).as("建草稿失败：%s", r.body()).isEqualTo(201);
            return json(r).get("id").asLong();
        }

        @Test
        @DisplayName("全图：指标带血缘，字段带反向影响，四层图都在")
        void fullGraph() throws Exception {
            long vid = lineageDraft();

            var body = json(get("/api/v1/versions/" + vid + "/lineage"));

            assertThat(body.get("model").asText()).isEqualTo("lin");
            var metric = body.get("metrics").get(0);
            assertThat(metric.get("name").asText()).isEqualTo("revenue");
            assertThat(metric.get("trace").get("fields").toString()).contains("orders.amount");
            assertThat(metric.get("trace").get("physical").toString()).contains("dw.orders");

            // 列详情必须带类型与描述 —— 界面上不看名字就知道这是什么
            var col = metric.get("trace").get("columns").get(0);
            assertThat(col.get("datatype").asText()).isEqualTo("DECIMAL");
            assertThat(col.get("description").asText()).isEqualTo("订单总额");

            // 字段的反向影响。按名字找 dataset —— 顺序由模型内部的有序映射
            // 决定，不写死下标（写死会在加一张表时莫名其妙地断）
            tools.jackson.databind.JsonNode orders = null;
            for (var d : body.get("datasets")) {
                if ("orders".equals(d.get("name").asText())) {
                    orders = d;
                }
            }
            assertThat(orders).as("datasets 里应该有 orders").isNotNull();
            tools.jackson.databind.JsonNode amountField = null;
            for (var c : orders.get("columns")) {
                if ("amount".equals(c.get("field").asText())) {
                    amountField = c;
                }
            }
            assertThat(amountField).as("orders 里应该有 amount").isNotNull();
            assertThat(amountField.get("impact").get("metrics").toString()).contains("revenue");

            // 四层图
            assertThat(body.get("graph").get("nodes")).isNotEmpty();
            assertThat(body.get("graph").get("edges")).isNotEmpty();
        }

        @Test
        @DisplayName("?metric=X 只回这一个指标的血缘")
        void singleMetric() throws Exception {
            long vid = lineageDraft();

            var body = json(get("/api/v1/versions/" + vid + "/lineage?metric=revenue"));

            assertThat(body.get("trace").get("metric").asText()).isEqualTo("revenue");
            assertThat(body.has("metrics"))
                    .as("单点查询不该把全图也塞进来").isFalse();
        }

        @Test
        @DisplayName("未知指标 → 404，并列出可用的 —— 空结果会被当成「不依赖任何东西」")
        void unknownMetric() throws Exception {
            long vid = lineageDraft();

            var r = get("/api/v1/versions/" + vid + "/lineage?metric=ghost");

            assertThat(r.statusCode()).isEqualTo(404);
            assertThat(json(r).get("code").asText()).isEqualTo("unknown_metric");
            assertThat(json(r).get("details").get("available").toString())
                    .contains("revenue");
        }

        @Test
        @DisplayName("?field=Y 回反向影响；只用于 join 的字段要报关系")
        void singleField() throws Exception {
            long vid = lineageDraft();

            // customer_id 不在任何指标表达式里，但它是 join 键
            var body = json(get("/api/v1/versions/" + vid + "/lineage?field=orders.customer_id"));

            assertThat(body.get("impact").get("metrics")).isEmpty();
            assertThat(body.get("impact").get("relationships").toString())
                    .contains("orders_to_customers");
            assertThat(body.get("impact").get("noImpact").asBoolean())
                    .as("用在 join 里的字段改了会影响查询，不能说「没影响」")
                    .isFalse();
        }

        @Test
        @DisplayName("版本不存在 → 404")
        void unknownVersion() throws Exception {
            assertThat(get("/api/v1/versions/99999/lineage").statusCode()).isEqualTo(404);
        }

        @Test
        @DisplayName("文档解析不了 → 400 并说明原因，不是 500")
        void badDoc() throws Exception {
            // 建草稿时后端就校验文档，坏文档进不了库。要验血缘端点自己
            // 的 400 分支，只能绕过接口直接写一条坏 doc —— 这模拟的是
            // 「库里的文档被手改坏了」，真实会发生。
            var created = post("/api/v1/models",
                    "{\"name\":\"badlin\",\"description\":\"t\"}");
            assertThat(created.statusCode()).isEqualTo(201);
            long modelId = json(created).get("id").asLong();
            var versionMapper = TestDb.mapper(ds,
                    com.liusongbo.cairn.web.mapper.CairnModelVersionMapper.class);
            var draft = new com.liusongbo.cairn.web.entity.CairnModelVersion();
            draft.setModelId(modelId);
            draft.setVersionNo(versionMapper.selectMaxVersionNo(modelId) + 1);
            draft.setStatus(com.liusongbo.cairn.web.entity.CairnModelVersion.Status.DRAFT);
            draft.setDoc(MODEL);
            draft.setRev(1);
            draft.setCreatedBy("t");
            draft.setCreatedAt(java.time.Instant.now());
            draft.setUpdatedBy("t");
            draft.setUpdatedAt(java.time.Instant.now());
            versionMapper.insert(draft);
            var v = versionMapper.selectById(draft.getId());
            conn().createStatement().executeUpdate(
                    "UPDATE cairn_model_version SET doc = 'datasets: nope' WHERE id = " + v.getId());

            var res = get("/api/v1/versions/" + v.getId() + "/lineage");

            assertThat(res.statusCode()).isEqualTo(400);
            assertThat(json(res).get("code").asText()).isEqualTo("bad_doc");
        }

        @Test
        @DisplayName("非 GET → 405")
        void wrongMethod() throws Exception {
            long vid = lineageDraft();

            assertThat(post("/api/v1/versions/" + vid + "/lineage", "{}").statusCode())
                    .isEqualTo(405);
        }
    }

    @Nested
    @DisplayName("跨模型血缘：已发布模型之间靠什么连起来")
    class CrossModel {

        /** 建模型、建草稿、写内容、发布。返回版本 id。 */
        private long publishModel(String name, String doc) throws Exception {
            var created = post("/api/v1/models",
                    "{\"name\":\"" + name + "\",\"description\":\"t\"}");
            assertThat(created.statusCode()).as("建模型失败：%s", created.body())
                    .isEqualTo(201);
            var seed = JSON.createObjectNode().put("doc", doc);
            var draft = post("/api/v1/models/" + name + "/versions", seed.toString());
            assertThat(draft.statusCode()).as("建草稿失败：%s", draft.body())
                    .isEqualTo(201);
            long id = json(draft).get("id").asLong();
            var pub = post("/api/v1/versions/" + id + "/publish", "{\"by\":\"t\"}");
            assertThat(pub.statusCode()).as("发布失败：%s", pub.body()).isEqualTo(200);
            return id;
        }

        private static final String A = """
                version: "0.3.0.dev0"
                name: a
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: region
                        expression: {sql: region}
                        datatype: String
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {concept: Region}
                """;

        private static final String B = """
                version: "0.3.0.dev0"
                name: b
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: region
                        expression: {sql: region}
                        datatype: String
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {concept: Region}
                """;

        @Test
        @DisplayName("两个已发布模型共享表与概念 → 报出两条强连接")
        void sharedTableAndConcept() throws Exception {
            publishModel("a", A);
            publishModel("b", B);

            var body = json(get("/api/v1/lineage"));

            assertThat(body.get("models").toString()).contains("a").contains("b");
            var links = body.get("links");
            assertThat(links).isNotEmpty();
            var kinds = new java.util.HashSet<String>();
            links.forEach(l -> kinds.add(l.get("kind").asText()));
            assertThat(kinds).contains("PHYSICAL_TABLE", "CONCEPT");
        }

        @Test
        @DisplayName("草稿不参与 —— 它还没生效，算进来会误导")
        void draftsExcluded() throws Exception {
            publishModel("a", A);
            // b 只建草稿，不发布
            post("/api/v1/models", "{\"name\":\"b\",\"description\":\"t\"}");
            post("/api/v1/models/b/versions",
                    JSON.createObjectNode().put("doc", B).toString());

            var body = json(get("/api/v1/lineage"));

            assertThat(body.get("models").toString())
                    .contains("a")
                    .doesNotContain("b");
            assertThat(body.get("links")).isEmpty();
        }

        @Test
        @DisplayName("没有已发布模型时给一句说明，不是空对象")
        void noPublishedModels() throws Exception {
            var body = json(get("/api/v1/lineage"));

            assertThat(body.get("models")).isEmpty();
            assertThat(body.get("note").asText()).contains("还没有已发布");
        }

        @Test
        @DisplayName("只有一个已发布模型时说清「跨模型要两个以上」")
        void singlePublishedModel() throws Exception {
            publishModel("a", A);

            var body = json(get("/api/v1/lineage"));

            assertThat(body.get("note").asText()).contains("两个以上");
        }

        @Test
        @DisplayName("图里每条边两端都是存在的节点")
        void graphConsistent() throws Exception {
            publishModel("a", A);
            publishModel("b", B);

            var body = json(get("/api/v1/lineage"));
            var graph = body.get("graph");
            var ids = new java.util.ArrayList<String>();
            graph.get("nodes").forEach(n -> ids.add(n.get("id").asText()));
            // 节点 id 形如 model:a，边两端也是这个形式

            assertThat(ids).isNotEmpty();
            graph.get("edges").forEach(e -> {
                assertThat(ids).contains(e.get("from").asText());
                assertThat(ids).contains(e.get("to").asText());
            });
        }

        @Test
        @DisplayName("非 GET → 405")
        void wrongMethod() throws Exception {
            assertThat(post("/api/v1/lineage", "{}").statusCode()).isEqualTo(405);
        }
    }

    @Nested
    @DisplayName("权限策略：读写、热更新、试算")
    class Policy {

        private static final String POLICY = """
                default: deny
                rules:
                  - name: 销售看华东
                    roles: [sales]
                    dataset: orders
                    effect: allow
                    rows:
                      - field: orders.region
                        operator: EQ
                        value: $attr.region
                    mask: [orders.amount]
                  - name: 财务看全部
                    roles: [finance]
                    dataset: orders
                    effect: allow
                """;

        /** 建并发布模型 m（含 orders.region / amount / revenue）。 */
        private void publish() throws Exception {
            post("/api/v1/models", "{\"name\":\"m\",\"description\":\"t\"}");
            var draft = post("/api/v1/models/m/versions",
                    JSON.createObjectNode().put("doc", MODEL).toString());
            long id = json(draft).get("id").asLong();
            assertThat(post("/api/v1/versions/" + id + "/publish", "{\"by\":\"t\"}").statusCode())
                    .isEqualTo(200);
        }

        private HttpResponse<String> save(String doc, int rev) throws Exception {
            return put("/api/v1/policy",
                    JSON.createObjectNode().put("doc", doc).put("rev", rev).put("by", "t")
                            .toString());
        }

        @Test
        @DisplayName("从未配置时 GET 说清楚「现在全拒」")
        void emptySaysDenyAll() throws Exception {
            var body = json(get("/api/v1/policy"));

            assertThat(body.get("configured").asBoolean()).isFalse();
            assertThat(body.get("rev").asInt()).isZero();
            assertThat(body.get("note").asText()).contains("全部拒绝");
        }

        @Test
        @DisplayName("保存后 GET 能读回来，带解析后的规则摘要")
        void roundTrip() throws Exception {
            assertThat(save(POLICY, 0).statusCode()).isEqualTo(200);

            var body = json(get("/api/v1/policy"));

            assertThat(body.get("configured").asBoolean()).isTrue();
            assertThat(body.get("rev").asInt()).isEqualTo(1);
            assertThat(body.get("ruleCount").asInt()).isEqualTo(2);
            assertThat(body.get("parsed").get("default").asText()).isEqualTo("deny");
            assertThat(body.get("parsed").get("rules").toString()).contains("销售看华东");
        }

        @Test
        @DisplayName("保存时通知查询侧 —— 不通知的话运维以为改了没生效")
        void saveNotifiesListener() throws Exception {
            save(POLICY, 0);

            var policy = admin.queryService().policy();
            assertThat(policy).isInstanceOf(
                    com.liusongbo.cairn.spec.auth.RuleBasedPolicy.class);
            assertThat(((com.liusongbo.cairn.spec.auth.RuleBasedPolicy) policy).rules().size())
                    .isEqualTo(2);
            assertThat(admin.activePolicy()).isInstanceOf(
                    com.liusongbo.cairn.spec.auth.RuleBasedPolicy.class);
        }

        @Test
        @DisplayName("rev 不匹配 → 409，不覆盖别人的改动")
        void optimisticLock() throws Exception {
            save(POLICY, 0);

            var r = save(POLICY, 0);

            assertThat(r.statusCode()).isEqualTo(409);
            assertThat(json(r).get("code").asText()).isEqualTo("conflict");
            assertThat(json(r).get("details").get("actualRev").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("格式错 → 400 且**不写库**（存进去的一定能用）")
        void badPolicyRejected() throws Exception {
            var r = save("rules:\n  - effect: allow\n", 0);

            assertThat(r.statusCode()).isEqualTo(400);
            assertThat(json(r).get("code").asText()).isEqualTo("bad_policy");
            // 消息要点到具体是哪条规则缺什么，不能只说「格式错误」
            assertThat(json(r).get("message").asText()).contains("name");
            // 库里还是空的
            assertThat(json(get("/api/v1/policy")).get("configured").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("库里的规则行坏了 → GET 照样返回原文 + parseError（要能看着原文修）")
        void brokenStoredPolicyStillReadable() throws Exception {
            save(POLICY, 0);
            // 拆表后以规则行为准：把某条规则的 effect 改成非法值模拟库里的坏数据
            conn().createStatement().executeUpdate(
                    "UPDATE cairn_policy_rule SET effect = 'notanoption' WHERE position = 1000");

            var body = json(get("/api/v1/policy"));

            assertThat(body.get("doc").asText()).contains("销售看华东");
            assertThat(body.get("parseError").asText()).isNotBlank();
        }

        @Test
        @DisplayName("非 GET / PUT → 405")
        void wrongMethod() throws Exception {
            assertThat(post("/api/v1/policy", "{}").statusCode()).isEqualTo(405);
        }

        // ── 试算 ──

        private HttpResponse<String> check(String body) throws Exception {
            return post("/api/v1/policy/check", body);
        }

        @Test
        @DisplayName("销售看 orders：命中行级规则，看到 $attr 解析后的条件")
        void checkRowScope() throws Exception {
            publish();
            save(POLICY, 0);

            var body = json(check("""
                    {"user":"alice","roles":["sales"],"attrs":{"region":"east"},
                     "model":"m","dataset":"orders"}
                    """));

            assertThat(body.get("datasetVerdict").asText()).isEqualTo("ALLOW");
            assertThat(body.get("rowScope").get("kind").asText()).isEqualTo("RESTRICTED");
            assertThat(body.get("rowScope").get("filters").toString()).contains("east");
            // 两条规则都命中（一条给行级、一条给脱敏），先到的那条决定 verdict
            assertThat(body.get("datasetExplain").asText()).contains("销售");
        }

        @Test
        @DisplayName("没角色 → DENY，并且说清楚是「没有规则匹配」")
        void checkDenied() throws Exception {
            publish();
            save(POLICY, 0);

            var body = json(check("""
                    {"user":"bob","model":"m","dataset":"orders"}
                    """));

            assertThat(body.get("datasetVerdict").asText()).isEqualTo("DENY");
            assertThat(body.get("datasetExplain").asText()).contains("默认拒绝");
        }

        @Test
        @DisplayName("属性缺失 → 行级作用域是 DENIED，不是「不限」")
        void checkMissingAttr() throws Exception {
            publish();
            save(POLICY, 0);

            var body = json(check("""
                    {"user":"alice","roles":["sales"],"model":"m","dataset":"orders"}
                    """));

            // 这条是最容易配错的：属性没给，绝不能退化成「看全部」
            assertThat(body.get("rowScope").get("kind").asText()).isEqualTo("DENIED");
        }

        @Test
        @DisplayName("指标维度也能试算")
        void checkMetric() throws Exception {
            publish();
            save("""
                    default: deny
                    rules:
                      - name: 财务能看营收
                        roles: [finance]
                        metric: revenue
                        effect: allow
                    """, 0);

            var ok = json(check("""
                    {"user":"f","roles":["finance"],"model":"m","metric":"revenue"}
                    """));
            assertThat(ok.get("metricVerdict").asText()).isEqualTo("ALLOW");

            var no = json(check("""
                    {"user":"f","roles":["sales"],"model":"m","metric":"revenue"}
                    """));
            assertThat(no.get("metricVerdict").asText()).isEqualTo("DENY");
        }

        @Test
        @DisplayName("模型没发布 → 409，而不是拿草稿算一个假答案")
        void checkUnpublishedModel() throws Exception {
            post("/api/v1/models", "{\"name\":\"d\",\"description\":\"t\"}");
            post("/api/v1/models/d/versions",
                    JSON.createObjectNode().put("doc", MODEL).toString());

            var r = check("{\"user\":\"a\",\"model\":\"d\",\"dataset\":\"orders\"}");

            assertThat(r.statusCode()).isEqualTo(409);
            assertThat(json(r).get("code").asText()).isEqualTo("model_not_published");
        }

        @Test
        @DisplayName("模型里没有这张表 → 404 并列出可用的")
        void checkUnknownDataset() throws Exception {
            publish();

            var r = check("{\"user\":\"a\",\"model\":\"m\",\"dataset\":\"nope\"}");

            assertThat(r.statusCode()).isEqualTo(404);
            assertThat(json(r).get("details").get("available").toString()).contains("orders");
        }

        @Test
        @DisplayName("**只填身份时也要有结果** —— 返回空对象会让界面渲染出一个空框")
        void checkIdentityOnlyReturnsMatchedRules() throws Exception {
            // 真 bug：点「试算」时模型/表都没填，接口返回 {user, roles} 就完了，
            // 前端渲染成一块空的绿框 —— 用户以为按钮坏了。
            publish();
            save(POLICY, 0);

            var body = json(check("""
                    {"user":"alice","roles":["sales"],"attrs":{"region":"east"}}
                    """));

            assertThat(body.get("matchedCount").asInt()).isPositive();
            assertThat(body.get("matchedRules")).isNotEmpty();
            assertThat(body.get("note").asText()).contains("模型").contains("表");
        }

        @Test
        @DisplayName("身份匹配不到任何规则时，说清是按 default 处理")
        void checkIdentityOnlyNoMatch() throws Exception {
            publish();
            save(POLICY, 0);

            var body = json(check("{\"user\":\"bob\"}"));

            assertThat(body.get("matchedCount").asInt()).isZero();
            assertThat(body.get("note").asText()).contains("default").contains("deny");
        }

        @Test
        @DisplayName("非 POST → 405")
        void checkWrongMethod() throws Exception {
            assertThat(get("/api/v1/policy/check").statusCode()).isEqualTo(405);
        }

        @Test
        @DisplayName("行级条件的值渲染成人能读的，不是 record 的 toString")
        void filterValueIsRendered() throws Exception {
            publish();
            save(POLICY, 0);

            var body = json(check("""
                    {"user":"alice","roles":["sales"],"attrs":{"region":"east"},
                     "model":"m","dataset":"orders"}
                    """));

            // 曾经输出 Text[value=east] —— 界面上像程序崩了
            var filters = body.get("rowScope").get("filters");
            assertThat(filters.get(0).get("value").asText()).isEqualTo("east");
        }

        @Test
        @DisplayName("试算结果带脱敏列 —— ALLOW 不等于看到原值")
        void checkReportsMasked() throws Exception {
            publish();
            save(POLICY, 0);

            var body = json(check("""
                    {"user":"alice","roles":["sales"],"attrs":{"region":"east"},
                     "model":"m","dataset":"orders"}
                    """));

            // 返回的是表内裸字段名（规则里写全名或裸名都行，这里统一成裸名）
            assertThat(body.get("maskedFields").toString()).contains("\"amount\"");
        }

        @Test
        @DisplayName("行级条件引用不存在的字段 → 试算当场报出来")
        void checkReportsBadRowField() throws Exception {
            publish();
            save("""
                    default: deny
                    rules:
                      - name: 引用了不存在的列
                        roles: [sales]
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.nosuch
                            operator: EQ
                            value: east
                    """, 0);

            var body = json(check("""
                    {"user":"a","roles":["sales"],"model":"m","dataset":"orders"}
                    """));

            assertThat(body.get("badRowFields").toString()).contains("orders.nosuch");
        }

        @Test
        @DisplayName("被挡住的规则要报出来 —— 它写了但永远不会生效")
        void shadowedRulesReported() throws Exception {
            save("""
                    default: deny
                    rules:
                      - name: 销售能看
                        roles: [sales]
                        dataset: orders
                        effect: allow
                      - name: 销售看不到金额
                        roles: [sales]
                        dataset: orders
                        effect: allow
                        mask: [amount]
                    """, 0);

            var body = json(get("/api/v1/policy"));

            assertThat(body.get("shadowedRules").toString()).contains("销售看不到金额");
        }

        @Test
        @DisplayName("规则拆表：保存后逐条落库，可按 id 增删改")
        void rulesStoredAsRows() throws Exception {
            save(POLICY, 0);

            var list = json(get("/api/v1/policy/rules"));
            assertThat(list.get("rules").size()).isEqualTo(2);
            assertThat(list.get("rules").get(0).get("name").asText()).isEqualTo("销售看华东");
            assertThat(list.get("rules").get(0).get("position").asInt()).isEqualTo(1000);
            assertThat(list.get("rules").get(1).get("position").asInt()).isEqualTo(2000);

            int rev = json(get("/api/v1/policy")).get("rev").asInt();
            long id = list.get("rules").get(1).get("id").asLong();
            var r = put("/api/v1/policy/rules/" + id,
                    JSON.createObjectNode()
                            .put("name", "财务看全部").put("dataset", "orders")
                            .put("effect", "allow").put("rev", rev).put("by", "t")
                            .toString());
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(json(r).get("rev").asInt()).isEqualTo(rev + 1);
        }

        @Test
        @DisplayName("新增/删除/重排规则都推进 rev 并通知查询侧")
        void ruleCrudAndReorder() throws Exception {
            save(POLICY, 0);

            // 新增
            int rev = json(get("/api/v1/policy")).get("rev").asInt();
            var created = post("/api/v1/policy/rules", """
                    {"name":"临时规则","dataset":"orders","effect":"deny","rev":%d,"by":"t"}
                    """.formatted(rev));
            assertThat(created.statusCode()).isEqualTo(201);
            long newId = json(created).get("rule").get("id").asLong();
            assertThat(json(created).get("ruleCount").asInt()).isEqualTo(3);
            rev = json(created).get("rev").asInt();

            // 重排：把新规则挪到最前
            var ids = new java.util.ArrayList<Long>();
            ids.add(newId);
            for (var n : json(get("/api/v1/policy/rules")).get("rules")) {
                if (n.get("id").asLong() != newId) ids.add(n.get("id").asLong());
            }
            var body = JSON.createObjectNode();
            var arr = body.putArray("ids");
            ids.forEach(arr::add);
            body.put("rev", rev);
            body.put("by", "t");
            var reordered = post("/api/v1/policy/rules/reorder", body.toString());
            assertThat(reordered.statusCode()).isEqualTo(200);
            assertThat(json(get("/api/v1/policy/rules")).get("rules").get(0).get("name").asText())
                    .isEqualTo("临时规则");
            rev = json(reordered).get("rev").asInt();

            // 删除
            var deleted = del("/api/v1/policy/rules/" + newId + "?rev=" + rev + "&by=t");
            assertThat(deleted.statusCode()).isEqualTo(200);
            assertThat(json(deleted).get("ruleCount").asInt()).isEqualTo(2);
        }

        @Test
        @DisplayName("单条规则接口也做乐观锁：rev 不匹配 → 409")
        void ruleCrudConflict() throws Exception {
            save(POLICY, 0);
            long id = json(get("/api/v1/policy/rules")).get("rules").get(0).get("id").asLong();

            var r = put("/api/v1/policy/rules/" + id, """
                    {"name":"x","dataset":"orders","effect":"allow","rev":0,"by":"t"}
                    """);

            assertThat(r.statusCode()).isEqualTo(409);
            assertThat(json(r).get("code").asText()).isEqualTo("conflict");
        }

        @Test
        @DisplayName("角色权限矩阵：按角色 × 表/指标给出判定、行级与脱敏")
        void matrix() throws Exception {
            publish();
            save(POLICY, 0);

            var m = json(get("/api/v1/policy/matrix?model=m"));

            assertThat(m.get("roles").toString()).contains("sales").contains("finance")
                    .contains("__anonymous__");
            var model = m.get("models").get(0);
            assertThat(model.get("name").asText()).isEqualTo("m");
            var orders = model.get("datasets").get(0);
            assertThat(orders.get("name").asText()).isEqualTo("orders");
            var sales = orders.get("cells").get("sales");
            assertThat(sales.get("verdict").asText()).isEqualTo("ALLOW");
            assertThat(sales.get("rule").asText()).isEqualTo("销售看华东");
            assertThat(sales.get("rowScope").get("kind").asText()).isEqualTo("RESTRICTED");
            assertThat(sales.get("maskedFields").toString()).contains("amount");
            // 没有规则的角色 → DENY
            assertThat(orders.get("cells").get("__anonymous__").get("verdict").asText())
                    .isEqualTo("DENY");
            // 指标：无专门指标规则时退到所属表规则 → sales 的 revenue 也 ALLOW
            var revenue = model.get("metrics").get(0);
            assertThat(revenue.get("name").asText()).isEqualTo("revenue");
            assertThat(revenue.get("cells").get("sales").get("verdict").asText()).isEqualTo("ALLOW");
        }

        @Test
        @DisplayName("--open 下界面要知道策略没生效")
        void openModeNotEnforced() throws Exception {
            admin.setPolicyEnforced(false);

            var body = json(get("/api/v1/policy"));

            assertThat(body.get("enforced").asBoolean()).isFalse();
            assertThat(body.get("note").asText()).contains("--open");
        }
    }

    @Nested
    @DisplayName("数据源注册：登记、试连、名字与模型前缀对不上")
    class DataSources {

        private HttpResponse<String> create(String body) throws Exception {
            return post("/api/v1/datasources", body);
        }

        @Test
        @DisplayName("一开始是空的")
        void empty() throws Exception {
            var body = json(get("/api/v1/datasources"));

            assertThat(body.get("datasources")).isEmpty();
            assertThat(body.get("wildcardFallback").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("登记后能读回来，且**不返回密码**")
        void createAndList() throws Exception {
            var r = create("""
                    {"name":"dw","jdbcUrl":"jdbc:mysql://h:3306/x","username":"ro",
                     "dialect":"mysql","description":"数仓","password":"s3cret",
                     "poolMaxSize":7,"poolMinIdle":1}
                    """);

            assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
            var created = json(r);
            assertThat(created.get("passwordSet").asBoolean()).isTrue();
            assertThat(created.get("pool").get("maxSize").asInt()).isEqualTo(7);
            assertThat(created.get("pool").get("minIdle").asInt()).isEqualTo(1);

            var list = json(get("/api/v1/datasources"));
            var ds = list.get("datasources").get(0);
            assertThat(ds.get("name").asText()).isEqualTo("dw");
            assertThat(ds.get("dialect").asText()).isEqualTo("mysql");
            // **响应里不能有密码字段（明文或密文）**
            assertThat(ds.has("password")).isFalse();
            assertThat(ds.has("passwordEnc")).isFalse();
            assertThat(ds.has("passwordEnv")).isFalse();
            assertThat(ds.get("passwordSet").asBoolean()).isTrue();
            assertThat(ds.get("pool").get("maxSize").asInt()).isEqualTo(7);
            assertThat(ds.get("pool").get("connectionTimeoutMs").asLong()).isEqualTo(10_000L);
            // 库里存的必须是密文，不能是明文
            try (var c = conn();
                 var st = c.prepareStatement("SELECT password_enc FROM cairn_datasource WHERE name='dw'");
                 var rs = st.executeQuery()) {
                assertThat(rs.next()).isTrue();
                String enc = rs.getString(1);
                assertThat(enc).isNotNull().startsWith("v1:local:").doesNotContain("s3cret");
            }
        }

        @Test
        @DisplayName("名字非法 → 400（它要拼进环境变量名）")
        void badName() throws Exception {
            var r = create("""
                    {"name":"a b","jdbcUrl":"jdbc:mysql://h/x"}
                    """);

            assertThat(r.statusCode()).isEqualTo(400);
            assertThat(json(r).get("message").asText()).contains("字母");
        }

        @Test
        @DisplayName("重名 → 400")
        void duplicate() throws Exception {
            create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://h/x\"}");

            var r = create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://h/y\"}");

            assertThat(r.statusCode()).isEqualTo(400);
            assertThat(json(r).get("message").asText()).contains("已存在");
        }

        @Test
        @DisplayName("改名不影响已保存的密码与池参数")
        void renameKeepsPassword() throws Exception {
            create("""
                    {"name":"dw","jdbcUrl":"jdbc:mysql://h/x","password":"pw","poolMaxSize":5}
                    """);

            var r = put("/api/v1/datasources/dw", """
                    {"name":"warehouse","rev":1}
                    """);

            assertThat(r.statusCode()).isEqualTo(200);
            var body = json(r);
            assertThat(body.get("name").asText()).isEqualTo("warehouse");
            assertThat(body.get("passwordSet").asBoolean()).isTrue();
            assertThat(body.get("pool").get("maxSize").asInt()).isEqualTo(5);
            // 不传 password 就保持原密码
            assertThat(body.has("note")).isFalse();
        }

        @Test
        @DisplayName("不传 password 保持原密码；传空串清除密码")
        void clearPassword() throws Exception {
            create("""
                    {"name":"dw","jdbcUrl":"jdbc:mysql://h/x","password":"pw"}
                    """);
            put("/api/v1/datasources/dw", """
                    {"username":"newuser","rev":1}
                    """);
            var list = json(get("/api/v1/datasources"));
            assertThat(list.get("datasources").get(0).get("passwordSet").asBoolean()).isTrue();

            var r = put("/api/v1/datasources/dw", """
                    {"password":"","rev":2}
                    """);
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(json(r).get("passwordSet").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("非法池参数 → 400")
        void badPool() throws Exception {
            var r = create("""
                    {"name":"dw","jdbcUrl":"jdbc:mysql://h/x","poolMaxSize":0}
                    """);
            assertThat(r.statusCode()).isEqualTo(400);
        }

        @Test
        @DisplayName("试连：没有保存密码 → 明确说缺密码，不是「连接失败」")
        void testWithoutPassword() throws Exception {
            create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://127.0.0.1:1/x\"}");

            var body = json(post("/api/v1/datasources/dw/test", null));

            assertThat(body.get("ok").asBoolean()).isFalse();
            assertThat(body.get("message").asText()).contains("没有保存密码");
        }

        @Test
        @DisplayName("列出模型引用的 source 前缀，并标明有没有登记")
        void reportsReferencedPrefixes() throws Exception {
            // 发布一个 source 前缀是 dw 的模型
            post("/api/v1/models", "{\"name\":\"m\",\"description\":\"t\"}");
            var draft = post("/api/v1/models/m/versions",
                    JSON.createObjectNode().put("doc", """
                            version: "0.3.0.dev0"
                            name: m
                            datasets:
                              - name: orders
                                source: dw.orders
                                primary_key: [id]
                                fields:
                                  - name: id
                                    expression: {sql: id}
                            """).toString());
            long id = json(draft).get("id").asLong();
            post("/api/v1/versions/" + id + "/publish", "{\"by\":\"t\"}");

            var body = json(get("/api/v1/datasources"));
            var refs = body.get("referenced");

            assertThat(refs.toString()).contains("dw");
            assertThat(refs.get(0).get("registered").asBoolean()).isFalse();

            // 登记之后就应该显示已登记
            create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://h/x\"}");
            var after = json(get("/api/v1/datasources"));
            assertThat(after.get("referenced").get(0).get("registered").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("删除是软删 —— 名字可以重新登记")
        void softDelete() throws Exception {
            create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://h/x\"}");

            assertThat(del("/api/v1/datasources/dw").statusCode()).isEqualTo(200);
            assertThat(json(get("/api/v1/datasources")).get("datasources")).isEmpty();

            assertThat(create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://h/y\"}")
                    .statusCode()).isEqualTo(201);
        }

        @Test
        @DisplayName("登记数据源后无需重启，运行态立即显示为已生效")
        void hotReloadVisibleInList() throws Exception {
            var before = json(get("/api/v1/datasources"));
            assertThat(before.get("activeDatasources")).isEmpty();
            assertThat(before.get("registryDriven").asBoolean()).isFalse();
            assertThat(before.get("reloadError").isNull()).isTrue();

            create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://h:3306/x\",\"username\":\"ro\",\"dialect\":\"mysql\",\"password\":\"pw\"}");

            var after = json(get("/api/v1/datasources"));
            assertThat(after.get("activeDatasources").toString()).contains("dw");
            assertThat(after.get("registryDriven").asBoolean()).isTrue();
            assertThat(after.get("activeDialect").asText()).isEqualTo("mysql");
            assertThat(after.get("reloadError").isNull()).isTrue();

            del("/api/v1/datasources/dw");
            var gone = json(get("/api/v1/datasources"));
            assertThat(gone.get("activeDatasources")).isEmpty();
            assertThat(gone.get("registryDriven").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("登记的数据源连不上时建池不失败（懒连接），reload 不报错")
        void unreachableDatasourceIsLazy() throws Exception {
            var r = create("{\"name\":\"dw\",\"jdbcUrl\":\"jdbc:mysql://127.0.0.1:1/x\",\"username\":\"ro\",\"dialect\":\"mysql\",\"password\":\"pw\"}");
            assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
            var list = json(get("/api/v1/datasources"));
            assertThat(list.get("activeDatasources").toString()).contains("dw");
            assertThat(list.get("reloadError").isNull()).isTrue();
        }

        @Test
        @DisplayName("不存在的数据源 → 404")
        void missing() throws Exception {
            assertThat(put("/api/v1/datasources/nope", "{\"rev\":1}").statusCode())
                    .isEqualTo(404);
            assertThat(del("/api/v1/datasources/nope").statusCode()).isEqualTo(404);
            assertThat(post("/api/v1/datasources/nope/test", null).statusCode())
                    .isEqualTo(404);
        }
    }

    @Nested
    @DisplayName("跨模型搜索：这个指标在哪")
    class Search {

        private void publish(String name, String doc) throws Exception {
            post("/api/v1/models", "{\"name\":\"" + name + "\",\"description\":\"t\"}");
            var draft = post("/api/v1/models/" + name + "/versions",
                    JSON.createObjectNode().put("doc", doc).toString());
            long id = json(draft).get("id").asLong();
            post("/api/v1/versions/" + id + "/publish", "{\"by\":\"t\"}");
        }

        private static final String A = """
                version: "0.3.0.dev0"
                name: a
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                        description: 订单总额
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                        description: 营收
                """;

        private static final String B = """
                version: "0.3.0.dev0"
                name: b
                datasets:
                  - name: bookings
                    source: dw.bookings
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                    metrics:
                      - name: booked_revenue
                        expression: {sql: SUM(x)}
                        datatype: Decimal
                        description: 账面营收
                """;

        @Test
        @DisplayName("按名字搜，跨模型命中")
        void byName() throws Exception {
            publish("a", A);
            publish("b", B);

            var body = json(get("/api/v1/search?q=revenue"));

            var hits = body.get("hits");
            assertThat(hits.toString()).contains("a.revenue").contains("b.booked_revenue");
        }

        @Test
        @DisplayName("按业务说明搜 —— 用户记得「算营收的那个」，不记得叫什么")
        void byDescription() throws Exception {
            publish("a", A);

            var body = json(get("/api/v1/search?q=%E8%90%A5%E6%94%B6"));

            assertThat(body.get("hits").toString()).contains("a.revenue");
        }

        @Test
        @DisplayName("字段的 qualified 带表名 —— 光一个 amount 在几十个模型里没法定位")
        void fieldQualifiedByDataset() throws Exception {
            publish("a", A);

            var body = json(get("/api/v1/search?q=amount&kind=FIELD"));

            var hit = body.get("hits").get(0);
            assertThat(hit.get("qualified").asText()).isEqualTo("orders.amount");
            assertThat(hit.get("owner").asText()).isEqualTo("orders");
        }

        @Test
        @DisplayName("草稿不参与 —— 搜到用不了的东西比搜不到更糟")
        void draftsExcluded() throws Exception {
            post("/api/v1/models", "{\"name\":\"d\",\"description\":\"t\"}");
            post("/api/v1/models/d/versions", JSON.createObjectNode().put("doc", A).toString());

            var body = json(get("/api/v1/search?q=revenue"));

            assertThat(body.get("hits")).isEmpty();
            // 并且要说清楚为什么是空的
            assertThat(body.get("note").asText()).contains("没有已发布版本");
        }

        @Test
        @DisplayName("空关键字返回空 —— 那叫浏览，不叫搜索")
        void emptyKeyword() throws Exception {
            publish("a", A);

            var body = json(get("/api/v1/search?q="));

            assertThat(body.get("hits")).isEmpty();
            assertThat(body.get("note").asText()).contains("关键字");
        }

        @Test
        @DisplayName("kind 过滤只返回那一类")
        void kindFilter() throws Exception {
            publish("a", A);

            var metrics = json(get("/api/v1/search?q=amount&kind=METRIC"));
            // revenue 的表达式里含 amount，但它的名字与说明都不含 —— 不该命中
            assertThat(metrics.get("hits")).isEmpty();

            var fields = json(get("/api/v1/search?q=amount&kind=FIELD"));
            assertThat(fields.get("hits")).isNotEmpty();
        }

        @Test
        @DisplayName("非 GET → 405")
        void wrongMethod() throws Exception {
            assertThat(post("/api/v1/search?q=x", "{}").statusCode()).isEqualTo(405);
        }
    }

    @Nested
    @DisplayName("治理：健康度、责任人、评论")
    class Governance {

        /** 建一个已发布的模型，返回模型名。健康度只对已发布模型算。 */
        private String publishModel(String name) throws Exception {
            var created = post("/api/v1/models",
                    "{\"name\":\"" + name + "\",\"description\":\"t\"}");
            assertThat(created.statusCode()).isEqualTo(201);
            String doc = MODEL.replace("name: m", "name: " + name);
            var seed = JSON.createObjectNode().put("doc", doc);
            var versions = post("/api/v1/models/" + name + "/versions", seed.toString());
            assertThat(versions.statusCode()).as("建草稿失败：%s", versions.body())
                    .isEqualTo(201);
            long id = json(versions).get("id").asLong();

            var pub = post("/api/v1/versions/" + id + "/publish", null);
            assertThat(pub.statusCode()).as("发布失败：%s", pub.body()).isEqualTo(200);
            return name;
        }

        @Test
        @DisplayName("健康度只算已发布模型 —— 草稿不构成生产风险")
        void healthOnlyPublished() throws Exception {
            // 库里有自动建的 default（未发布），再发一个真的
            publishModel("live");

            var body = json(get("/api/v1/health"));

            var names = new java.util.ArrayList<String>();
            body.get("models").forEach(n -> names.add(n.get("model").asText()));
            assertThat(names).containsExactly("live");
            assertThat(body.get("summary").get("modelCount").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("MODEL 缺基数时，健康度判为不可用并点名那条关系")
        void missingCardinalityBlocks() throws Exception {
            // 这个模型没有 relationships，所以缺基数这条不该触发；
            // 用一份带关系但没基数的文档
            var created = post("/api/v1/models",
                    "{\"name\":\"bad\",\"description\":\"t\"}");
            assertThat(created.statusCode()).isEqualTo(201);
            String doc = """
                    version: "0.3.0.dev0"
                    name: bad
                    datasets:
                      - name: a
                        source: dw.a
                        primary_key: [id]
                        fields: [{name: id, expression: {sql: id}}]
                      - name: b
                        source: dw.b
                        primary_key: [id]
                        fields: [{name: id, expression: {sql: id}}]
                    relationships:
                      - name: a_to_b
                        from: a
                        to: b
                        from_columns: [id]
                        to_columns: [id]
                    """;
            var seed = JSON.createObjectNode().put("doc", doc);
            long id = json(post("/api/v1/models/bad/versions", seed.toString()))
                    .get("id").asLong();
            assertThat(post("/api/v1/versions/" + id + "/publish", null).statusCode())
                    .isEqualTo(200);

            var body = json(get("/api/v1/health"));
            var m = body.get("models").get(0);

            assertThat(m.get("usable").asBoolean()).isFalse();
            assertThat(m.get("blocking").asInt()).isEqualTo(1);
            var card = m.get("checks").findValues("id").stream()
                    .filter(n -> n.asText().equals("cardinality")).findFirst().orElseThrow();
            assertThat(card).isNotNull();
            // 具体点到了那条关系
            assertThat(m.get("checks").toString()).contains("a_to_b");
        }

        @Test
        @DisplayName("责任人：指标不存在时拒绝，避免制造无意义的孤儿")
        void ownerRequiresExistingMetric() throws Exception {
            publishModel("retail");

            var bad = put("/api/v1/owners", """
                    {"model":"retail","metric":"no_such_metric","owner":"alice"}
                    """.strip());

            assertThat(bad.statusCode()).isEqualTo(400);
            assertThat(json(bad).get("code").asText()).isEqualTo("unknown_metric");
        }

        @Test
        @DisplayName("责任人：模型没发布时拒绝 —— 挂在不生效的指标上没有意义")
        void ownerRequiresPublishedModel() throws Exception {
            var bad = put("/api/v1/owners", """
                    {"model":"default","metric":"revenue","owner":"alice"}
                    """.strip());

            assertThat(bad.statusCode()).isEqualTo(404);
        }

        @Test
        @DisplayName("责任人：保存后能读回，且带 rev 做并发保护")
        void ownerRoundTrip() throws Exception {
            publishModel("retail");

            var saved = put("/api/v1/owners", """
                    {"model":"retail","metric":"revenue","owner":"alice",
                     "backup":"bob","sla":"每日 08:00 前","reviewDays":90,"by":"ops"}
                    """.strip());
            assertThat(saved.statusCode()).as("保存失败：%s", saved.body()).isEqualTo(200);
            assertThat(json(saved).get("rev").asInt()).isEqualTo(1);

            var list = json(get("/api/v1/owners"));
            assertThat(list.get("owners")).hasSize(1);
            assertThat(list.get("owners").get(0).get("owner").asText()).isEqualTo("alice");
        }

        @Test
        @DisplayName("责任人：全空时 400，不写出「有记录没人负责」的状态")
        void ownerRejectsBlankRecord() throws Exception {
            publishModel("retail");

            var blank = put("/api/v1/owners",
                    "{\"model\":\"retail\",\"metric\":\"revenue\"}");

            assertThat(blank.statusCode()).isEqualTo(400);
            assertThat(json(blank).get("message").asText()).contains("至少填一项");

            // 库里不该留下这条记录
            assertThat(json(get("/api/v1/owners")).get("owners")).isEmpty();
        }

        @Test
        @DisplayName("责任人：rev 过期时 409，不覆盖别人的修改")
        void ownerOptimisticLock() throws Exception {
            publishModel("retail");
            put("/api/v1/owners", """
                    {"model":"retail","metric":"revenue","owner":"alice"}
                    """.strip());

            var stale = put("/api/v1/owners", """
                    {"model":"retail","metric":"revenue","owner":"eve","rev":99}
                    """.strip());

            assertThat(stale.statusCode()).isEqualTo(409);
        }

        @Test
        @DisplayName("评论：追加后读回，同一条主体下按时间正序")
        void commentRoundTrip() throws Exception {
            var a = post("/api/v1/comments", """
                    {"subject":"model:retail","body":"口径按签收日","author":"alice"}
                    """.strip());
            assertThat(a.statusCode()).isEqualTo(201);

            post("/api/v1/comments", """
                    {"subject":"model:retail","body":"已确认","author":"bob"}
                    """.strip());

            var list = json(get("/api/v1/comments?subject=model:retail"));
            assertThat(list.get("comments")).hasSize(2);
            assertThat(list.get("comments").get(0).get("body").asText())
                    .isEqualTo("口径按签收日");
        }

        @Test
        @DisplayName("评论：不提供编辑与删除 —— 追加式")
        void commentsAreAppendOnly() throws Exception {
            assertThat(put("/api/v1/comments", "{}").statusCode())
                    .as("PUT 应当被拒绝").isEqualTo(405);
            assertThat(del("/api/v1/comments?subject=model:x").statusCode())
                    .as("DELETE 应当被拒绝").isEqualTo(405);
        }

        @Test
        @DisplayName("评论：主体拼错时 400，并说清格式")
        void commentBadSubject() throws Exception {
            var bad = post("/api/v1/comments", """
                    {"subject":"retail","body":"x"}
                    """.strip());

            assertThat(bad.statusCode()).isEqualTo(400);
            assertThat(json(bad).get("message").asText()).contains("model:");
        }

        @Test
        @DisplayName("体检跑一轮：首次报基线")
        void healthRunBaseline() throws Exception {
            publishModel("retail");

            var run = post("/api/v1/health/run", "{}");

            assertThat(run.statusCode()).isEqualTo(200);
            var body = json(run);
            assertThat(body.get("notifications")).hasSize(1);
            assertThat(body.get("notifications").get(0).get("kind").asText())
                    .isEqualTo("BASELINE");
        }

        @Test
        @DisplayName("体检跑第二轮：结论没变就不播报")
        void secondRunIsQuiet() throws Exception {
            publishModel("retail");
            post("/api/v1/health/run", "{}");

            var again = json(post("/api/v1/health/run", "{}"));

            assertThat(again.get("notifications"))
                    .as("同样的模型跑两次，不该再播一遍 —— 那就是噪音")
                    .isEmpty();
        }

        @Test
        @DisplayName("体检历史能读回快照")
        void healthHistory() throws Exception {
            publishModel("retail");
            post("/api/v1/health/run", "{}");

            var h = json(get("/api/v1/health/history?model=retail&days=30"));

            assertThat(h.get("points")).isNotEmpty();
        }
    }

    @Nested
    @DisplayName("模型列表：服务端分页与搜索")
    class ModelPaging {

        private void mk(String name) throws Exception {
            post("/api/v1/models", "{\"name\":\"" + name + "\",\"description\":\"t\"}");
        }

        /**
         * 建库时会自动建一个 `default` 模型（ensureDefaultModel）。
         * 断言里要把它算进去 —— 不写死总数，按「建了几个 + 1」算。
         */
        private int baseCount() throws Exception {
            return json(get("/api/v1/models")).get("models").size();
        }

        @Test
        @DisplayName("分页只返回那一页，但统计是全量")
        void paging() throws Exception {
            int base = baseCount();
            mk("aaa");
            mk("bbb");
            mk("ccc");
            int all = base + 3;

            var body = json(get("/api/v1/models?page=1&size=2"));

            assertThat(body.get("models")).hasSize(2);
            assertThat(body.get("total").asInt()).isEqualTo(all);
            // 统计条要的是全量 —— 当前页的统计没有意义
            assertThat(body.get("totals").get("unpublished").asInt()).isEqualTo(all);

            var p2 = json(get("/api/v1/models?page=2&size=2"));
            assertThat(p2.get("total").asInt()).isEqualTo(all);
            assertThat(p2.get("models")).hasSize(2);
        }

        @Test
        @DisplayName("搜索在服务端做 —— 分页之后前端筛选只筛得到当前页")
        void searchOnServer() throws Exception {
            mk("retail");
            mk("finance");

            var body = json(get("/api/v1/models?q=ret"));

            assertThat(body.get("total").asInt()).isEqualTo(1);
            assertThat(body.get("models").get(0).get("name").asText()).isEqualTo("retail");
            // 统计仍然是全量（包含 default）
            assertThat(body.get("totals").get("unpublished").asInt())
                    .isGreaterThan(1);
        }

        @Test
        @DisplayName("不带分页参数时返回全部 —— 兼容老前端与「别处要全部模型」")
        void noPagingReturnsAll() throws Exception {
            mk("a");
            mk("b");

            var body = json(get("/api/v1/models"));

            assertThat(body.get("models")).hasSize(baseCount());
            assertThat(body.has("page")).isFalse();
        }

        @Test
        @DisplayName("按状态筛")
        void byStatus() throws Exception {
            mk("a");
            mk("b");

            var body = json(get("/api/v1/models?status=unpublished"));

            // 新建的都没发布
            assertThat(body.get("total").asInt()).isGreaterThanOrEqualTo(2);
            body.get("models").forEach(m ->
                    assertThat(m.get("published").asBoolean()).isFalse());
        }
    }

}
