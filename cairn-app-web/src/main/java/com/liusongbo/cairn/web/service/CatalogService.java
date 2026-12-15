package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.config.CatalogSearch;
import com.liusongbo.cairn.web.config.DataSourceStore;
import com.liusongbo.cairn.web.config.ModelStore;
import com.liusongbo.cairn.web.dto.DataSourceCreateRequest;
import com.liusongbo.cairn.web.dto.DataSourceUpdateRequest;
import com.liusongbo.cairn.web.dto.TryRequest;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 跨模型搜索、数据源注册、试查转发。 */
@Service
public class CatalogService {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final AdminContext ctx;

    public CatalogService(AdminContext ctx) {
        this.ctx = ctx;
    }

    // ── 搜索 ──

    public Map<String, Object> search(String keyword, String kind, Integer limitParam)
            throws SQLException {
        if (keyword == null || keyword.isBlank()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("hits", List.of());
            empty.put("note", "给一个关键字。空关键字不搜索。");
            return empty;
        }
        int limit = limitParam == null ? 100 : limitParam;
        var result = new CatalogSearch(ctx.store()).search(keyword, kind, limit);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("keyword", keyword.trim());
        out.put("scannedModels", result.scannedModels());
        out.put("totalModels", result.totalModels());
        if (result.scannedModels() < result.totalModels()) {
            out.put("note", (result.totalModels() - result.scannedModels())
                    + " 个模型没有已发布版本，不参与搜索。");
        }
        List<Map<String, Object>> hits = new ArrayList<>();
        for (var h : result.hits()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("kind", h.kind());
            n.put("model", h.model());
            n.put("qualified", h.qualified());
            n.put("name", h.name());
            AdminContext.putIfNotNull(n, "owner", h.owner());
            AdminContext.putIfNotNull(n, "description", h.description());
            AdminContext.putIfNotNull(n, "datatype", h.datatype());
            hits.add(n);
        }
        out.put("hits", hits);
        out.put("truncated", result.hits().size() >= limit);
        return out;
    }

    // ── 数据源 ──

    public Map<String, Object> listDataSources() throws SQLException {
        List<Map<String, Object>> arr = new ArrayList<>();
        var registered = ctx.dataSources().list();
        for (var e : registered) {
            arr.add(dsJson(e));
        }
        var used = ctx.referencedPrefixes();
        var names = new TreeSet<String>();
        for (var e : registered) {
            names.add(e.name());
        }
        List<Map<String, Object>> refs = new ArrayList<>();
        for (String u : used) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("prefix", u);
            n.put("registered", names.contains(u));
            refs.add(n);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasources", arr);
        out.put("referenced", refs);
        out.put("wildcardFallback", names.contains("*"));
        return out;
    }

    private static Map<String, Object> dsJson(DataSourceStore.Entry e) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", e.id());
        n.put("name", e.name());
        n.put("jdbcUrl", e.jdbcUrl());
        n.put("username", e.username());
        n.put("dialect", e.dialect());
        n.put("passwordEnv", e.passwordEnv());
        n.put("description", e.description());
        n.put("rev", e.rev());
        n.put("updatedBy", e.updatedBy());
        n.put("passwordPresent", System.getenv(e.passwordEnv()) != null);
        return n;
    }

    public Map<String, Object> createDataSource(DataSourceCreateRequest req) throws SQLException {
        String name = AdminContext.requireText(req.name(), "name");
        String url = AdminContext.requireText(req.jdbcUrl(), "jdbcUrl");
        String dialect = AdminContext.textOr(req.dialect(), "mysql");
        String user = AdminContext.textOr(req.username(), "");
        String desc = AdminContext.textOr(req.description(), "");
        String by = AdminContext.textOr(req.by(), "console");

        long id = ctx.dataSources().create(name, url, user, dialect, desc, by);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("passwordEnv", DataSourceStore.passwordEnvName(name));
        out.put("passwordPresent", System.getenv(
                DataSourceStore.passwordEnvName(name)) != null);
        return out;
    }

    public Map<String, Object> updateDataSource(String name, DataSourceUpdateRequest req)
            throws SQLException {
        var existing = ctx.dataSources().byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        String newName = req.name() == null ? existing.name() : req.name();
        String url = req.jdbcUrl() == null ? existing.jdbcUrl() : req.jdbcUrl();
        String dialect = req.dialect() == null ? existing.dialect() : req.dialect();
        String user = req.username() == null ? existing.username() : req.username();
        String desc = req.description() == null ? existing.description() : req.description();
        int rev = req.rev() == null ? existing.rev() : req.rev();
        String by = AdminContext.textOr(req.by(), "console");

        int next = ctx.dataSources().update(existing.id(), newName, url, user, dialect,
                desc, rev, by);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rev", next);
        out.put("name", newName);
        out.put("passwordEnv", DataSourceStore.passwordEnvName(newName));
        if (!newName.equals(existing.name())) {
            out.put("note", "名字改了，密码环境变量也跟着变成 "
                    + DataSourceStore.passwordEnvName(newName)
                    + "。记得同步导出。");
        }
        return out;
    }

    public Map<String, Object> deleteDataSource(String name) throws SQLException {
        var existing = ctx.dataSources().byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        ctx.dataSources().delete(name);
        return AdminContext.map("status", "deleted", "name", name);
    }

    public Map<String, Object> testDataSource(String name) throws SQLException {
        var existing = ctx.dataSources().byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        var r = ctx.dataSources().test(existing);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("elapsedMs", r.elapsedMs());
        AdminContext.putIfNotNull(out, "product", r.product());
        out.put("message", r.message());
        out.put("passwordEnv", existing.passwordEnv());
        return out;
    }

    // ── 试查 ──

    public Map<String, Object> tryQuery(TryRequest req) {
        if (ctx.queryBase() == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "unavailable");
            out.put("message", "配置台没有连上查询服务，试查不可用。"
                    + "（{@code cairn serve --store} 会同时起两者）");
            return out;
        }
        String user = AdminContext.textOr(req.user(), "anonymous");
        JsonNode query = req.query();
        if (query == null || !query.isObject()) {
            throw new RequestValidationException(400, "bad_request",
                    "缺 query（要试查的那次查询）");
        }

        var forwardReq = HttpRequest.newBuilder(
                        URI.create(ctx.queryBase() + "/query"))
                .header("Content-Type", "application/json")
                .header("X-Cairn-User", user);
        List<String> roles = req.roles() == null ? List.of() : req.roles();
        if (!roles.isEmpty()) {
            forwardReq.header("X-Cairn-Roles", String.join(",", roles));
        }
        if (req.attrs() != null) {
            req.attrs().forEach((k, v) -> forwardReq.header(
                    "X-Cairn-Attr-" + k,
                    URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8)));
        }

        HttpResponse<String> resp;
        try {
            resp = HttpClient.newHttpClient().send(
                    forwardReq.POST(HttpRequest.BodyPublishers
                            .ofString(query.toString(), StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RequestValidationException(502, "unreachable", "试查被中断");
        } catch (Exception e) {
            throw new RequestValidationException(502, "unreachable",
                    "连不上查询服务：" + e.getMessage());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("httpStatus", resp.statusCode());
        JsonNode parsed;
        try {
            parsed = JSON.readTree(resp.body());
        } catch (JacksonException e) {
            parsed = null;
        }
        if (parsed != null) {
            out.put("result", parsed);
        } else {
            out.put("raw", resp.body());
        }
        out.put("asUser", user);
        out.put("asRoles", roles);
        return out;
    }
}
