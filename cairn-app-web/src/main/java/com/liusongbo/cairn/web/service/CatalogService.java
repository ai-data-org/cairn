package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.web.http.RequestValidationException;
import com.liusongbo.cairn.web.security.CairnIamSupport;
import org.springframework.beans.factory.annotation.Value;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.dto.TryRequest;
import com.liusongbo.cairn.web.util.AdminSupport;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 跨模型搜索、试查转发。 */
@Service
public class CatalogService {

    private final CairnModelMapper models;
    private final CairnModelVersionMapper versions;
    private final CairnQueryService queryService;
    private final boolean iamEnabled;

    public CatalogService(CairnModelMapper models, CairnModelVersionMapper versions,
                          CairnQueryService queryService,
                          @Value("${cairn.iam.enabled:false}") boolean iamEnabled) {
        this.models = models;
        this.versions = versions;
        this.queryService = queryService;
        this.iamEnabled = iamEnabled;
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
        var result = new CatalogSearch(models, versions).search(keyword, kind, limit);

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

    // ── 试查 ──

    public Map<String, Object> tryQuery(TryRequest req) {
        String user = AdminSupport.textOr(req == null ? null : req.user(), "anonymous");
        JsonNode query = req == null ? null : req.query();
        if (query == null || !query.isObject()) {
            throw new RequestValidationException(400, "bad_request",
                    "缺 query（要试查的那次查询）");
        }
        List<String> roles;
        Principal who;
        if (iamEnabled) {
            // IAM 模式：忽略请求体里的自填身份，强制使用已认证主体
            who = CairnIamSupport.currentPrincipal();
            user = who.userId();
            roles = new ArrayList<>(who.roles());
        } else {
            roles = req.roles() == null ? List.of() : req.roles();
            Set<String> roleSet = new LinkedHashSet<>(roles);
            Map<String, String> attrs = new LinkedHashMap<>();
            if (req.attrs() != null) {
                req.attrs().forEach((k, v) -> attrs.put(k, String.valueOf(v)));
            }
            who = new Principal(user, roleSet, attrs);
        }
        var result = queryService.query(query, who);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("httpStatus", result.httpStatus());
        out.put("result", result.body());
        out.put("asUser", user);
        out.put("asRoles", roles);
        return out;
    }
}
