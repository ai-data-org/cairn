package com.liusongbo.cairn.web.util;

import com.liusongbo.cairn.spec.ossie.ConceptReferences;
import com.liusongbo.cairn.web.entity.CairnModelVersion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 配置台服务共用的无状态辅助：响应 Map 构造、文本校验与影响面视图。 */
public final class AdminSupport {

    private AdminSupport() {
    }

    public static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    public static void putIfNotNull(Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    public static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少字段：" + field);
        }
        return value;
    }

    public static String textOr(String value, String fallback) {
        return value == null ? fallback : value;
    }

    public static String optionalText(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public static String yamlScalar(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\"";
    }

    /** 影响面 JSON 形态：预览与发布共用。 */
    public static Map<String, Object> impactBody(
            Map<String, List<ConceptReferences.Reference>> impact) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> affected = new ArrayList<>();
        int total = 0;
        for (var e : impact.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", e.getKey());
            List<Map<String, Object>> fields = new ArrayList<>();
            for (var r : e.getValue()) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("dataset", r.dataset());
                f.put("field", r.field());
                f.put("concept", r.concept());
                fields.add(f);
            }
            m.put("fields", fields);
            affected.add(m);
            total += e.getValue().size();
        }
        out.put("affectedModels", affected);
        out.put("affectedFieldCount", total);
        if (total > 0) {
            out.put("warning", "这次发布让 " + impact.size() + " 个已发布模型的 "
                    + total + " 个字段变成悬空引用。按这些概念筛选将不再展开子类型，"
                    + "但查询不会报错 —— 请尽快修模型，或恢复被删除的概念。");
        }
        return out;
    }

    /** 逗号分隔字符串 → 去空白、去空项的列表；null/空白返回空列表。 */
    public static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** 一个模型版本的完整视图。 */
    public static Map<String, Object> versionMap(CairnModelVersion v) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", v.getId());
        o.put("modelId", v.getModelId());
        o.put("versionNo", v.getVersionNo());
        o.put("status", v.getStatus().name());
        o.put("rev", v.getRev());
        o.put("createdBy", v.getCreatedBy());
        o.put("updatedBy", v.getUpdatedBy());
        o.put("doc", v.getDoc());
        return o;
    }
}
