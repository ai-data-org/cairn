package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree;
import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.dto.PolicyCheckRequest;
import com.liusongbo.cairn.web.config.CairnModelRepository;
import com.liusongbo.cairn.web.config.CairnPolicyRepository;
import com.liusongbo.cairn.web.config.ModelDocuments;
import com.liusongbo.cairn.web.config.OptimisticLockConflictException;
import com.liusongbo.cairn.web.dto.SavePolicyRequest;
import com.liusongbo.cairn.web.support.AdminSupport;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 权限策略：读、保存、结构化改写、试算。 */
@Service
public class PolicyService {

    private final CairnModelRepository store;
    private final CairnPolicyRepository accessPolicies;
    private final PolicyRuntime policyRuntime;

    public PolicyService(CairnModelRepository store, CairnPolicyRepository accessPolicies,
                         PolicyRuntime policyRuntime) {
        this.store = store;
        this.accessPolicies = accessPolicies;
        this.policyRuntime = policyRuntime;
    }

    public Map<String, Object> getPolicy() {
        var doc = accessPolicies.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("doc", doc.doc());
        out.put("rev", doc.rev());
        AdminSupport.putIfNotNull(out, "updatedBy", doc.updatedBy());
        if (doc.updatedAt() != null) {
            out.put("updatedAt", doc.updatedAt().toString());
        }
        out.put("configured", !doc.isEmpty());
        out.put("enforced", policyRuntime.enforced());

        if (doc.isEmpty()) {
            out.put("note", policyRuntime.enforced()
                    ? "还没有配置策略。当前全部拒绝 —— 任何查询都会返回 FORBIDDEN。"
                    : "还没有配置策略。服务以 --open 运行，查询全放行 —— "
                            + "策略存了也不会生效。");
            return out;
        }
        try {
            var p = PolicyLoader.load(doc.doc(), "cairn_access_policy");
            out.put("parsed", p.toMap());
            out.put("ruleCount", p.rules().size());
            out.put("shadowedRules", p.shadowedRules());
        } catch (PolicyLoader.PolicyFormatException e) {
            out.put("parseError", e.getMessage());
            out.put("ruleCount", 0);
        }
        return out;
    }

    public Map<String, Object> savePolicy(SavePolicyRequest req) {
        String doc = AdminSupport.requireText(req.doc(), "doc（策略文档原文）");
        int rev = req.rev() == null ? 0 : req.rev();
        String by = AdminSupport.textOr(req.by(), "unknown");

        int next;
        RuleBasedPolicy loaded;
        try {
            next = accessPolicies.save(doc, rev, by);
            loaded = accessPolicies.load();
        } catch (OptimisticLockConflictException e) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("expectedRev", e.expected());
            details.put("actualRev", e.actual());
            throw new RequestValidationException(409, "conflict", e.getMessage(), details);
        } catch (PolicyLoader.PolicyFormatException e) {
            throw new RequestValidationException(400, "bad_policy", e.getMessage());
        }
        policyRuntime.applySaved(loaded);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rev", next);
        out.put("ruleCount", loaded.rules().size());
        out.put("status", "saved");
        out.put("enforced", policyRuntime.enforced());
        if (!policyRuntime.enforced()) {
            out.put("note", "服务以 --open 运行，策略已保存但查询侧仍全放行。");
        }
        return out;
    }

    public Map<String, Object> structure(JsonNode parsed) {
        if (parsed == null || !parsed.isObject()) {
            throw new RequestValidationException(400, "bad_request",
                    "缺 parsed（{default, rules:[...]}）");
        }
        String doc;
        try {
            doc = ModelDocumentTree.write((ObjectNode) parsed);
        } catch (RuntimeException e) {
            throw new RequestValidationException(400, "bad_policy", e.getMessage());
        }
        try {
            PolicyLoader.load(doc, "表单写回");
        } catch (PolicyLoader.PolicyFormatException e) {
            throw new RequestValidationException(400, "bad_policy", e.getMessage());
        }
        return AdminSupport.map("doc", doc);
    }

    public Map<String, Object> check(PolicyCheckRequest req) {
        String user = AdminSupport.textOr(req.user(), "anonymous");
        Set<String> roles = new LinkedHashSet<>();
        if (req.roles() != null) {
            roles.addAll(req.roles());
        }
        Map<String, String> attrs = new LinkedHashMap<>();
        if (req.attrs() != null) {
            req.attrs().forEach((k, v) -> attrs.put(k, v));
        }
        var who = new Principal(user, roles, attrs);

        String modelName = AdminSupport.optionalText(req.model());
        String metricName = AdminSupport.optionalText(req.metric());
        String datasetName = AdminSupport.optionalText(req.dataset());

        RuleBasedPolicy rp = policyRuntime.checkPolicy();
        var policy = rp;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", user);
        out.put("enforced", policyRuntime.enforced());
        out.put("roles", new ArrayList<>(roles));
        AdminSupport.putIfNotNull(out, "metric", metricName);
        AdminSupport.putIfNotNull(out, "dataset", datasetName);

        SemanticModel model = null;
        if (modelName != null) {
            var summary = store.findModelByName(modelName).orElse(null);
            if (summary == null) {
                throw new RequestValidationException(404, "unknown_model",
                        "模型不存在：" + modelName);
            }
            var published = store.published(summary.id()).orElse(null);
            if (published == null) {
                throw new RequestValidationException(409, "model_not_published",
                        "模型「" + modelName + "」没有已发布版本，无法试算");
            }
            try {
                model = ModelDocuments.validate(published.getDoc());
            } catch (IllegalArgumentException e) {
                throw new RequestValidationException(400, "bad_doc", e.getMessage());
            }
        }

        if (metricName != null && model != null) {
            var m = model.metric(metricName).orElse(null);
            if (m == null) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("available", model.metrics().keySet());
                throw new RequestValidationException(404, "unknown_metric",
                        "模型里没有指标：" + metricName, details);
            }
            out.put("metricVerdict",
                    policy.canUseMetric(who, model, m) == AccessPolicy.Verdict.ALLOW
                            ? "ALLOW" : "DENY");
            out.put("metricExplain", rp.explain(who, metricName, null));
        }

        if (datasetName != null && model != null) {
            var d = model.dataset(datasetName).orElse(null);
            if (d == null) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("available", model.datasets().keySet());
                throw new RequestValidationException(404, "unknown_dataset",
                        "模型里没有表：" + datasetName, details);
            }
            out.put("datasetVerdict",
                    policy.canUseDataset(who, model, d) == AccessPolicy.Verdict.ALLOW
                            ? "ALLOW" : "DENY");
            out.put("datasetExplain", rp.explain(who, null, datasetName));

            var scope = policy.rowScope(who, model, d);

            if (scope instanceof RowScope.Restricted rr) {
                List<String> bad = new ArrayList<>();
                for (var f : rr.filters()) {
                    int dot = f.field().indexOf('.');
                    String ds = dot < 0 ? datasetName : f.field().substring(0, dot);
                    String fn = dot < 0 ? f.field() : f.field().substring(dot + 1);
                    var target = model.dataset(ds).orElse(null);
                    if (target == null) {
                        bad.add(f.field() + "（模型里没有表 " + ds + "）");
                    } else if (target.field(fn) == null) {
                        bad.add(f.field() + "（表 " + ds + " 里没有字段 " + fn + "）");
                    }
                }
                out.put("badRowFields", bad);
            }
            Map<String, Object> s = new LinkedHashMap<>();
            if (scope instanceof RowScope.Restricted r) {
                s.put("kind", "RESTRICTED");
                List<Map<String, Object>> fs = new ArrayList<>();
                for (var f : r.filters()) {
                    Map<String, Object> fo = new LinkedHashMap<>();
                    fo.put("field", f.field());
                    fo.put("operator", f.operator().name());
                    fo.put("value", renderValue(f.value()));
                    fs.add(fo);
                }
                s.put("filters", fs);
            } else if (scope instanceof RowScope.Unrestricted) {
                s.put("kind", "UNRESTRICTED");
            } else {
                s.put("kind", "DENIED");
                s.put("why", "这个身份在这张表上一行都看不到 —— "
                        + "可能是规则没命中，或行级条件引用的属性这个身份没有");
            }
            out.put("rowScope", s);

            var masked = policy.maskedFields(who, model, d);
            out.put("maskedFields", new ArrayList<>(masked));
        }

        if (metricName == null && datasetName == null) {
            List<Map<String, Object>> matched = new ArrayList<>();
            int n = 0;
            for (var r : rp.rules()) {
                if (r.roles().isEmpty() || who.roles().stream().anyMatch(r.roles()::contains)) {
                    Map<String, Object> ro = new LinkedHashMap<>();
                    ro.put("name", r.name());
                    ro.put("effect", r.effect().name().toLowerCase());
                    ro.put("roles", r.roles().isEmpty()
                            ? "所有人" : String.join(", ", r.roles()));
                    AdminSupport.putIfNotNull(ro, "dataset", r.dataset());
                    AdminSupport.putIfNotNull(ro, "metric", r.metric());
                    matched.add(ro);
                    n++;
                }
            }
            out.put("matchedRules", matched);
            out.put("matchedCount", n);
            out.put("note", n == 0
                    ? "这个身份没有匹配任何规则 —— 按 default: "
                            + rp.fallback().name().toLowerCase() + " 处理。"
                            + "要试算具体资源，请在上面填「模型」或「表」。"
                    : "这个身份匹配了 " + n + " 条规则。"
                            + "要看某张表上的最终判定，请在上面填「模型」与「表」。");
        }
        return out;
    }

    private static String renderValue(Filter.Value v) {
        return switch (v) {
            case Filter.Value.Text t -> t.value();
            case Filter.Value.Number n ->
                    n.value() == Math.rint(n.value())
                            ? String.valueOf((long) n.value())
                            : String.valueOf(n.value());
            case Filter.Value.Bool b -> String.valueOf(b.value());
            case Filter.Value.Null ignored -> "NULL";
            case Filter.Value.List l -> l.items().stream()
                    .map(PolicyService::renderValue)
                    .collect(Collectors.joining(", ", "[", "]"));
            case Filter.Value.Hierarchy h ->
                    h.concept() + " 树上从 " + renderValue(h.seed()) + " 出发";
        };
    }
}
