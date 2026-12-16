package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.config.CatalogSearch;
import com.liusongbo.cairn.web.dto.DataSourceCreateRequest;
import com.liusongbo.cairn.web.dto.DataSourceUpdateRequest;
import com.liusongbo.cairn.web.config.CairnDataSourceRepository;
import com.liusongbo.cairn.web.config.CairnModelRepository;
import com.liusongbo.cairn.web.dto.TryRequest;
import com.liusongbo.cairn.web.support.AdminSupport;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 跨模型搜索、数据源注册、试查转发。 */
@Service
public class CatalogService {

    private final CairnModelRepository store;
    private final CairnDataSourceRepository dataSources;
    private final PublishedModels publishedModels;
    private final CairnQueryService queryService;

    public CatalogService(CairnModelRepository store, CairnDataSourceRepository dataSources,
                          PublishedModels publishedModels, CairnQueryService queryService) {
        this.store = store;
        this.dataSources = dataSources;
        this.publishedModels = publishedModels;
        this.queryService = queryService;
    }

    // ── 搜索 ──

    public Map<String, Object> search(String keyword, String kind, Integer limitParam)
            {
        if (keyword == null || keyword.isBlank()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("hits", List.of());
            empty.put("note", "给一个关键字。空关键字不搜索。");
            return empty;
        }
        int limit = limitParam == null ? 100 : limitParam;
        var result = new CatalogSearch(store).search(keyword, kind, limit);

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
            AdminSupport.putIfNotNull(n, "owner", h.owner());
            AdminSupport.putIfNotNull(n, "description", h.description());
            AdminSupport.putIfNotNull(n, "datatype", h.datatype());
            hits.add(n);
        }
        out.put("hits", hits);
        out.put("truncated", result.hits().size() >= limit);
        return out;
    }

    // ── 数据源 ──

    public Map<String, Object> listDataSources() {
        List<Map<String, Object>> arr = new ArrayList<>();
        var registered = dataSources.list();
        for (var e : registered) {
            arr.add(dsJson(e));
        }
        var used = publishedModels.referencedPrefixes();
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

    private static Map<String, Object> dsJson(CairnDataSourceRepository.Entry e) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", e.id());
        n.put("name", e.name());
        n.put("jdbcUrl", e.jdbcUrl());
        n.put("username", e.username());
        n.put("dialect", e.dialect());
        n.put("description", e.description());
        n.put("rev", e.rev());
        n.put("updatedBy", e.updatedBy());
        // 密码的明文与密文都永不返回，只返回状态
        n.put("passwordSet", e.passwordSet());
        AdminSupport.putIfNotNull(n, "passwordKeyId", e.passwordKeyId());
        if (e.passwordUpdatedAt() != null) {
            n.put("passwordUpdatedAt", e.passwordUpdatedAt().toString());
        }
        n.put("pool", poolJson(e));
        return n;
    }

    private static Map<String, Object> poolJson(CairnDataSourceRepository.Entry e) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("maxSize", e.poolMaxSize());
        p.put("minIdle", e.poolMinIdle());
        p.put("connectionTimeoutMs", e.poolConnectionTimeoutMs());
        p.put("idleTimeoutMs", e.poolIdleTimeoutMs());
        p.put("maxLifetimeMs", e.poolMaxLifetimeMs());
        return p;
    }

    public Map<String, Object> createDataSource(DataSourceCreateRequest req) {
        String name = AdminSupport.requireText(req.name(), "name");
        String url = AdminSupport.requireText(req.jdbcUrl(), "jdbcUrl");
        String dialect = AdminSupport.textOr(req.dialect(), "mysql");
        String user = AdminSupport.textOr(req.username(), "");
        String desc = AdminSupport.textOr(req.description(), "");
        String by = AdminSupport.textOr(req.by(), "console");
        var pool = poolInput(req.poolMaxSize(), req.poolMinIdle(),
                req.poolConnectionTimeoutMs(), req.poolIdleTimeoutMs(),
                req.poolMaxLifetimeMs());

        long id = dataSources.create(name, url, user, dialect, desc,
                req.password(), pool, by);
        var created = dataSources.byName(name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("passwordSet", created != null && created.passwordSet());
        if (created != null) {
            out.put("pool", poolJson(created));
        }
        return out;
    }

    public Map<String, Object> updateDataSource(String name, DataSourceUpdateRequest req)
            {
        var existing = dataSources.byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        String newName = req.name() == null ? existing.name() : req.name();
        String url = req.jdbcUrl() == null ? existing.jdbcUrl() : req.jdbcUrl();
        String dialect = req.dialect() == null ? existing.dialect() : req.dialect();
        String user = req.username() == null ? existing.username() : req.username();
        String desc = req.description() == null ? existing.description() : req.description();
        int rev = req.rev() == null ? existing.rev() : req.rev();
        String by = AdminSupport.textOr(req.by(), "console");
        var pool = poolInput(req.poolMaxSize(), req.poolMinIdle(),
                req.poolConnectionTimeoutMs(), req.poolIdleTimeoutMs(),
                req.poolMaxLifetimeMs());

        int next = dataSources.update(existing.id(), newName, url, user, dialect,
                desc, req.password(), pool, rev, by);
        var updated = dataSources.byName(newName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rev", next);
        out.put("name", newName);
        out.put("passwordSet", updated != null && updated.passwordSet());
        if (updated != null) {
            out.put("pool", poolJson(updated));
        }
        if (req.password() != null) {
            out.put("note", req.password().isBlank()
                    ? "密码已清除。" : "密码已加密保存。");
        }
        return out;
    }

    private static CairnDataSourceRepository.PoolInput poolInput(Integer maxSize, Integer minIdle,
                                                       Long connectionTimeoutMs,
                                                       Long idleTimeoutMs,
                                                       Long maxLifetimeMs) {
        return new CairnDataSourceRepository.PoolInput(maxSize, minIdle, connectionTimeoutMs,
                idleTimeoutMs, maxLifetimeMs);
    }

    public Map<String, Object> deleteDataSource(String name) {
        var existing = dataSources.byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        dataSources.delete(name);
        return AdminSupport.map("status", "deleted", "name", name);
    }

    public Map<String, Object> testDataSource(String name) {
        var existing = dataSources.byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        var r = dataSources.test(existing);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("elapsedMs", r.elapsedMs());
        AdminSupport.putIfNotNull(out, "product", r.product());
        out.put("message", r.message());
        out.put("passwordSet", existing.passwordSet());
        return out;
    }

    // ── 试查 ──

    public Map<String, Object> tryQuery(TryRequest req) {
        String user = AdminSupport.textOr(req == null ? null : req.user(), "anonymous");
        JsonNode query = req == null ? null : req.query();
        if (query == null || !query.isObject()) {
            throw new RequestValidationException(400, "bad_request",
                    "缺 query（要试查的那次查询）");
        }
        List<String> roles = req.roles() == null ? List.of() : req.roles();
        Set<String> roleSet = new LinkedHashSet<>(roles);
        Map<String, String> attrs = new LinkedHashMap<>();
        if (req.attrs() != null) {
            req.attrs().forEach((k, v) -> attrs.put(k, String.valueOf(v)));
        }
        var who = new Principal(user, roleSet, attrs);
        var result = queryService.query(query, who);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("httpStatus", result.httpStatus());
        out.put("result", result.body());
        out.put("asUser", user);
        out.put("asRoles", roles);
        return out;
    }
}
