package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree;
import com.liusongbo.cairn.web.http.RequestValidationException;
import com.liusongbo.cairn.web.dto.PolicyCheckRequest;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.web.entity.CairnAccessPolicy;
import com.liusongbo.cairn.web.entity.CairnModel;
import com.liusongbo.cairn.web.entity.CairnModelVersion;
import com.liusongbo.cairn.web.entity.CairnPolicyRule;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;
import com.liusongbo.cairn.web.util.PolicyStore;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.util.CairnSeed;
import com.liusongbo.cairn.web.util.ModelDocuments;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import com.liusongbo.cairn.web.dto.PolicyReorderRequest;
import com.liusongbo.cairn.web.dto.PolicyRuleSaveRequest;
import com.liusongbo.cairn.web.dto.SavePolicyRequest;
import com.liusongbo.cairn.web.util.AdminSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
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

    private static final int POLICY_SINGLETON_ID = 1;

    private final CairnModelMapper models;
    private final CairnModelVersionMapper versions;
    private final CairnAccessPolicyMapper accessPolicies;
    private final CairnPolicyRuleMapper policyRules;
    private final PolicyRuntime policyRuntime;
    private final PublishedModels publishedModels;

    public PolicyService(CairnModelMapper models, CairnModelVersionMapper versions,
                         CairnAccessPolicyMapper accessPolicies,
                         CairnPolicyRuleMapper policyRules,
                         PolicyRuntime policyRuntime,
                         PublishedModels publishedModels) {
        this.models = models;
        this.versions = versions;
        this.accessPolicies = accessPolicies;
        this.policyRules = policyRules;
        this.policyRuntime = policyRuntime;
        this.publishedModels = publishedModels;
    }

    public Map<String, Object> getPolicy() {
        // 老库只有 doc 时先迁移到规则表（幂等），之后以规则行为准
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        var meta = PolicyStore.currentMeta(accessPolicies);
        List<CairnPolicyRule> rows = PolicyStore.listRules(policyRules);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rev", meta.rev());
        AdminSupport.putIfNotNull(out, "updatedBy", meta.updatedBy());
        if (meta.updatedAt() != null) {
            out.put("updatedAt", meta.updatedAt().toString());
        }
        boolean configured = PolicyStore.isConfigured(accessPolicies, policyRules);
        out.put("configured", configured);
        out.put("enforced", policyRuntime.enforced());

        if (!configured) {
            out.put("doc", meta.doc());
            out.put("note", policyRuntime.enforced()
                    ? "还没有配置策略。当前全部拒绝 —— 任何查询都会返回 FORBIDDEN。"
                    : "还没有配置策略。服务以 --open 运行，查询全放行 —— "
                            + "策略存了也不会生效。");
            return out;
        }
        try {
            var p = PolicyStore.compile(accessPolicies, policyRules);
            out.put("doc", PolicyStore.renderDoc(p));
            out.put("parsed", p.toMap());
            out.put("ruleCount", p.rules().size());
            out.put("shadowedRules", p.shadowedRules());
            List<Map<String, Object>> rules = new ArrayList<>();
            for (CairnPolicyRule r : rows) {
                Map<String, Object> ro = PolicyStore.ruleMap(r);
                ro.put("id", r.getId());
                ro.put("position", r.getPosition());
                rules.add(ro);
            }
            out.put("rules", rules);
        } catch (PolicyLoader.PolicyFormatException e) {
            // 规则行坏了：返回原文快照 + 解析错误，让运维看着修
            out.put("doc", meta.doc());
            out.put("parseError", e.getMessage());
            out.put("ruleCount", 0);
            List<Map<String, Object>> rules = new ArrayList<>();
            for (CairnPolicyRule r : rows) {
                Map<String, Object> ro = new LinkedHashMap<>();
                ro.put("id", r.getId());
                ro.put("position", r.getPosition());
                ro.put("name", r.getName());
                ro.put("rolesJson", r.getRolesJson());
                ro.put("metric", r.getMetric());
                ro.put("dataset", r.getDataset());
                ro.put("effect", r.getEffect());
                ro.put("rowsJson", r.getRowsJson());
                ro.put("maskJson", r.getMaskJson());
                rules.add(ro);
            }
            out.put("rules", rules);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> savePolicy(SavePolicyRequest req) {
        String doc = AdminSupport.requireText(req.doc(), "doc（策略文档原文）");
        int rev = req.rev() == null ? 0 : req.rev();
        String by = CairnIamSupport.actorOr(req.by(), "unknown");

        int next;
        RuleBasedPolicy loaded;
        try {
            next = savePolicyDoc(doc, rev, by);
            loaded = PolicyStore.load(accessPolicies, policyRules);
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
            var summary = models.selectOne(new LambdaQueryWrapper<CairnModel>()
                    .eq(CairnModel::getName, modelName)
                    .isNull(CairnModel::getDeletedAt));
            if (summary == null) {
                throw new RequestValidationException(404, "unknown_model",
                        "模型不存在：" + modelName);
            }
            var published = versions.selectPublishedByModelId(summary.getId());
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

    /**
     * 角色权限矩阵：每个角色（含「无角色」）在已发布模型的每张表 / 每个指标上的
     * 最终判定、行级范围与脱敏列。
     *
     * <p>这是**只读视图**，不是存储形态（ADR-0025）。规则仍然按顺序匹配、
     * 第一条命中生效；矩阵帮运维一眼看出「谁能看什么」，避免在几十条规则里
     * 靠脑推。行级条件里的 {@code $attr.xxx} 显示为原始引用 ——
     * 实际运行时取不到属性会拒绝，不会退化成「看全部」。
     */
    public Map<String, Object> matrix(String modelFilter) {
        String filter = AdminSupport.optionalText(modelFilter);
        RuleBasedPolicy rp;
        boolean configured;
        String parseError = null;
        var doc = CairnSeed.currentPolicy(accessPolicies);
        configured = !doc.isEmpty();
        if (!configured) {
            rp = RuleBasedPolicy.empty();
        } else {
            try {
                rp = CairnSeed.loadPolicy(accessPolicies);
            } catch (PolicyLoader.PolicyFormatException e) {
                rp = RuleBasedPolicy.empty();
                parseError = e.getMessage();
            }
        }

        java.util.TreeSet<String> roleSet = new java.util.TreeSet<>();
        for (var r : rp.rules()) {
            roleSet.addAll(r.roles());
        }
        List<String> roles = new ArrayList<>();
        roles.add(ANONYMOUS_ROLE);
        roles.addAll(roleSet);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enforced", policyRuntime.enforced());
        out.put("configured", configured);
        out.put("default", rp.fallback() == RuleBasedPolicy.Default.ALLOW ? "allow" : "deny");
        AdminSupport.putIfNotNull(out, "parseError", parseError);
        if (!configured) {
            out.put("note", "还没有配置策略 —— 矩阵里全部是 DENY（默认拒绝）。");
        } else if (parseError != null) {
            out.put("note", "库里的策略解析失败，查询侧已回退到全拒；矩阵按全拒显示。");
        }
        out.put("roles", roles);

        List<Map<String, Object>> modelList = new ArrayList<>();
        if (parseError == null) {
            for (var entry : publishedModels.all().entrySet()) {
                if (filter != null && !filter.equals(entry.getKey())) {
                    continue;
                }
                modelList.add(matrixOfModel(entry.getKey(), entry.getValue(), rp, roles));
            }
        }
        out.put("models", modelList);
        return out;
    }

    /** 「无角色」列的内部标识。不会与正常角色名冲突（规则里的角色名不会带双下划线前缀）。 */
    public static final String ANONYMOUS_ROLE = "__anonymous__";

    private static Map<String, Object> matrixOfModel(String modelName, SemanticModel model,
                                                     RuleBasedPolicy rp, List<String> roles) {
        List<Map<String, Object>> datasets = new ArrayList<>();
        for (String dsName : new java.util.TreeSet<>(model.datasets().keySet())) {
            Dataset d = model.datasets().get(dsName);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", d.name());
            Map<String, Object> cells = new LinkedHashMap<>();
            for (String role : roles) {
                cells.put(role, datasetCell(rp, principalOf(role), model, d));
            }
            row.put("cells", cells);
            datasets.add(row);
        }

        List<Map<String, Object>> metrics = new ArrayList<>();
        for (String metricName : new java.util.TreeSet<>(model.metrics().keySet())) {
            Metric m = model.metrics().get(metricName);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", m.name());
            AdminSupport.putIfNotNull(row, "owner", m.isDatasetScoped() ? m.owner() : null);
            Map<String, Object> cells = new LinkedHashMap<>();
            for (String role : roles) {
                cells.put(role, metricCell(rp, principalOf(role), model, m));
            }
            row.put("cells", cells);
            metrics.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", modelName);
        out.put("datasets", datasets);
        out.put("metrics", metrics);
        return out;
    }

    private static Principal principalOf(String role) {
        return ANONYMOUS_ROLE.equals(role)
                ? new Principal("matrix", java.util.Set.of(), Map.of())
                : new Principal("matrix", java.util.Set.of(role), Map.of());
    }

    private static Map<String, Object> datasetCell(RuleBasedPolicy rp, Principal who,
                                                   SemanticModel model, Dataset d) {
        Map<String, Object> cell = new LinkedHashMap<>();
        boolean allow = rp.canUseDataset(who, model, d) == AccessPolicy.Verdict.ALLOW;
        cell.put("verdict", allow ? "ALLOW" : "DENY");
        var rule = firstDatasetRule(rp, who, d.name());
        if (rule != null) {
            cell.put("rule", rule.name());
        }
        if (!allow) {
            return cell;
        }
        if (rule != null && rule.rows() != null) {
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("kind", "RESTRICTED");
            List<Map<String, Object>> fs = new ArrayList<>();
            for (var f : rule.rows()) {
                Map<String, Object> fo = new LinkedHashMap<>();
                fo.put("field", f.field());
                fo.put("operator", f.operator().name());
                if (f.value() != null) {
                    fo.put("value", f.value());
                }
                fs.add(fo);
            }
            scope.put("filters", fs);
            cell.put("rowScope", scope);
        } else {
            cell.put("rowScope", AdminSupport.map("kind", "UNRESTRICTED"));
        }
        var masked = rp.maskedFields(who, model, d);
        if (!masked.isEmpty()) {
            cell.put("maskedFields", new ArrayList<>(masked));
        }
        return cell;
    }

    private static Map<String, Object> metricCell(RuleBasedPolicy rp, Principal who,
                                                  SemanticModel model, Metric m) {
        Map<String, Object> cell = new LinkedHashMap<>();
        boolean allow = rp.canUseMetric(who, model, m) == AccessPolicy.Verdict.ALLOW;
        cell.put("verdict", allow ? "ALLOW" : "DENY");
        var rule = firstMetricRule(rp, who, model, m);
        if (rule != null) {
            cell.put("rule", rule.name());
        }
        return cell;
    }

    /** 与 {@link RuleBasedPolicy#canUseDataset} 相同的「第一条命中表级规则」。 */
    private static RuleBasedPolicy.Rule firstDatasetRule(RuleBasedPolicy rp, Principal who,
                                                         String datasetName) {
        for (var r : rp.rules()) {
            if (r.metric() != null) {
                continue;
            }
            if (!r.roles().isEmpty() && who.roles().stream().noneMatch(r.roles()::contains)) {
                continue;
            }
            if (r.dataset() != null && !r.dataset().equals(datasetName)) {
                continue;
            }
            return r;
        }
        return null;
    }

    /** 与 {@link RuleBasedPolicy#canUseMetric} 相同：先指标规则，再所属表的规则。 */
    private static RuleBasedPolicy.Rule firstMetricRule(RuleBasedPolicy rp, Principal who,
                                                        SemanticModel model, Metric m) {
        for (var r : rp.rules()) {
            if (r.metric() == null) {
                continue;
            }
            if (!r.roles().isEmpty() && who.roles().stream().noneMatch(r.roles()::contains)) {
                continue;
            }
            if (!r.metric().equals(m.name())) {
                continue;
            }
            // 与 canUseMetric 一致：不带表上下文查指标规则，带 dataset 的规则不命中。
            if (r.dataset() != null) {
                continue;
            }
            return r;
        }
        return m.isDatasetScoped() ? firstDatasetRule(rp, who, m.owner()) : null;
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

    // ────────────────────────────────────────────────────────
    // 持久化（Mapper 直连）
    // ────────────────────────────────────────────────────────

    private int savePolicyDoc(String doc, int expectedRev, String by) {
        RuleBasedPolicy parsed = PolicyLoader.load(doc, "提交的策略");
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        var cur = PolicyStore.currentMeta(accessPolicies);
        if (cur.rev() != expectedRev) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + cur.rev() + "）",
                    expectedRev, cur.rev());
        }
        int next = expectedRev + 1;
        Instant now = Instant.now();
        PolicyStore.replaceAll(accessPolicies, policyRules, doc, parsed, expectedRev, next, by, now);
        // 并发检查：更新路径下 replaceAll 用 rev 条件更新元数据；为 0 说明被抢先
        int actual = PolicyStore.currentMeta(accessPolicies).rev();
        if (actual != next) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + actual + "）",
                    expectedRev, actual);
        }
        return next;
    }

    // ────────────────────────────────────────────────────────
    // 规则行 CRUD（拆表后逐条维护）
    // ────────────────────────────────────────────────────────

    public Map<String, Object> listRules() {
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        var meta = PolicyStore.currentMeta(accessPolicies);
        List<Map<String, Object>> out = new ArrayList<>();
        for (CairnPolicyRule r : PolicyStore.listRules(policyRules)) {
            Map<String, Object> ro = PolicyStore.ruleMap(r);
            ro.put("id", r.getId());
            ro.put("position", r.getPosition());
            out.add(ro);
        }
        return AdminSupport.map("rules", out, "rev", meta.rev(),
                "configured", PolicyStore.isConfigured(accessPolicies, policyRules),
                "default", PolicyStore.compile(accessPolicies, policyRules).fallback() == RuleBasedPolicy.Default.ALLOW
                        ? "allow" : "deny");
    }

    @Transactional
    public Map<String, Object> createRule(PolicyRuleSaveRequest req) {
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        int expectedRev = req.rev() == null ? 0 : req.rev();
        String by = CairnIamSupport.actorOr(req.by(), "unknown");
        RuleBasedPolicy.Rule rule = parseRuleRequest(req);
        var meta = PolicyStore.currentMeta(accessPolicies);
        if (meta.rev() != expectedRev) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + meta.rev() + "）",
                    expectedRev, meta.rev());
        }
        List<CairnPolicyRule> rows = PolicyStore.listRules(policyRules);
        int nextPos = rows.isEmpty()
                ? PolicyStore.POSITION_GAP
                : rows.get(rows.size() - 1).getPosition() + PolicyStore.POSITION_GAP;
        CairnPolicyRule inserted = PolicyStore.insertRow(policyRules, nextPos, rule);

        int nextRev = expectedRev + 1;
        bumpMetaOrConflict(meta, expectedRev, nextRev, by);
        RuleBasedPolicy loaded = PolicyStore.compile(accessPolicies, policyRules);
        policyRuntime.applySaved(loaded);

        Map<String, Object> ro = PolicyStore.ruleMap(inserted);
        ro.put("id", inserted.getId());
        ro.put("position", inserted.getPosition());
        return AdminSupport.map("rule", ro, "rev", nextRev,
                "ruleCount", loaded.rules().size(), "status", "created",
                "enforced", policyRuntime.enforced());
    }

    @Transactional
    public Map<String, Object> updateRule(long id, PolicyRuleSaveRequest req) {
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        int expectedRev = req.rev() == null ? 0 : req.rev();
        String by = CairnIamSupport.actorOr(req.by(), "unknown");
        RuleBasedPolicy.Rule rule = parseRuleRequest(req);
        var meta = PolicyStore.currentMeta(accessPolicies);
        if (meta.rev() != expectedRev) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + meta.rev() + "）",
                    expectedRev, meta.rev());
        }
        CairnPolicyRule existing = policyRules.selectById(id);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "规则不存在：" + id);
        }
        CairnPolicyRule updated = PolicyStore.toRow(existing.getPosition(), rule);
        updated.setId(id);
        policyRules.updateById(updated);
        int nextRev = expectedRev + 1;
        bumpMetaOrConflict(meta, expectedRev, nextRev, by);
        RuleBasedPolicy loaded = PolicyStore.compile(accessPolicies, policyRules);
        policyRuntime.applySaved(loaded);
        Map<String, Object> ro = PolicyStore.ruleMap(updated);
        ro.put("id", updated.getId());
        ro.put("position", updated.getPosition());
        return AdminSupport.map("rule", ro, "rev", nextRev,
                "ruleCount", loaded.rules().size(), "status", "updated",
                "enforced", policyRuntime.enforced());
    }

    @Transactional
    public Map<String, Object> deleteRule(long id, Integer reqRev, String by) {
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        int expectedRev = reqRev == null ? 0 : reqRev;
        var meta = PolicyStore.currentMeta(accessPolicies);
        if (meta.rev() != expectedRev) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + meta.rev() + "）",
                    expectedRev, meta.rev());
        }
        CairnPolicyRule existing = policyRules.selectById(id);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "规则不存在：" + id);
        }
        policyRules.deleteById(id);
        int nextRev = expectedRev + 1;
        bumpMetaOrConflict(meta, expectedRev, nextRev, CairnIamSupport.actorOr(by, "unknown"));
        RuleBasedPolicy loaded = PolicyStore.compile(accessPolicies, policyRules);
        policyRuntime.applySaved(loaded);
        return AdminSupport.map("rev", nextRev,
                "ruleCount", loaded.rules().size(), "status", "deleted",
                "enforced", policyRuntime.enforced());
    }

    @Transactional
    public Map<String, Object> reorderRules(PolicyReorderRequest req) {
        PolicyStore.migrateLegacyDocIfNeeded(accessPolicies, policyRules);
        int expectedRev = req.rev() == null ? 0 : req.rev();
        String by = CairnIamSupport.actorOr(req.by(), "unknown");
        if (req.ids() == null) {
            throw new RequestValidationException(400, "bad_request", "缺少 ids（全部规则 id 的顺序列表）");
        }
        var meta = PolicyStore.currentMeta(accessPolicies);
        if (meta.rev() != expectedRev) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + meta.rev() + "）",
                    expectedRev, meta.rev());
        }
        List<CairnPolicyRule> rows = PolicyStore.listRules(policyRules);
        Set<Long> actual = new LinkedHashSet<>();
        for (CairnPolicyRule r : rows) {
            actual.add(r.getId());
        }
        Set<Long> requested = new LinkedHashSet<>(req.ids());
        if (requested.size() != req.ids().size() || !requested.equals(actual)) {
            throw new RequestValidationException(400, "bad_request",
                    "ids 必须恰好包含当前全部规则（不重复、不缺失）");
        }
        int pos = PolicyStore.POSITION_GAP;
        for (Long id : req.ids()) {
            policyRules.update(null, new LambdaUpdateWrapper<CairnPolicyRule>()
                    .eq(CairnPolicyRule::getId, id)
                    .set(CairnPolicyRule::getPosition, pos));
            pos += PolicyStore.POSITION_GAP;
        }
        int nextRev = expectedRev + 1;
        bumpMetaOrConflict(meta, expectedRev, nextRev, by);
        RuleBasedPolicy loaded = PolicyStore.compile(accessPolicies, policyRules);
        policyRuntime.applySaved(loaded);
        return AdminSupport.map("rev", nextRev,
                "ruleCount", loaded.rules().size(), "status", "reordered",
                "enforced", policyRuntime.enforced());
    }

    /**
     * 规则行被增删改后推进元数据 rev，并刷新导出快照 doc（这样 GET 的 doc
     * 始终与规则表一致，YAML 导出/编辑看到的是最新策略）。
     */
    private void bumpMetaOrConflict(CairnSeed.PolicyDoc meta, int expectedRev,
                                    int nextRev, String by) {
        // 用替换后的规则表编译出策略，再渲染快照
        String snapshot;
        String fallback;
        try {
            RuleBasedPolicy p = PolicyStore.compile(accessPolicies, policyRules);
            snapshot = PolicyStore.renderDoc(p);
            fallback = p.fallback() == RuleBasedPolicy.Default.ALLOW ? "allow" : "deny";
        } catch (PolicyLoader.PolicyFormatException e) {
            // 规则行坏了（理论上不会，因为刚校验过）：不覆盖旧 doc 快照
            snapshot = meta.doc();
            fallback = "deny";
        }
        int n = PolicyStore.bumpRev(accessPolicies, snapshot, fallback,
                expectedRev, nextRev, by, Instant.now());
        if (n == 0) {
            int actual = PolicyStore.currentMeta(accessPolicies).rev();
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + actual + "）",
                    expectedRev, actual);
        }
    }

    private RuleBasedPolicy.Rule parseRuleRequest(PolicyRuleSaveRequest req) {
        if (req == null) {
            throw new RequestValidationException(400, "bad_request", "缺少规则内容");
        }
        String name = AdminSupport.requireText(req.name(), "name（规则名）");
        Set<String> roles = new LinkedHashSet<>();
        if (req.roles() != null) {
            for (String r : req.roles()) {
                if (r != null && !r.isBlank()) {
                    roles.add(r.trim());
                }
            }
        }
        String metric = AdminSupport.optionalText(req.metric());
        String dataset = AdminSupport.optionalText(req.dataset());
        if (metric == null && dataset == null) {
            throw new RequestValidationException(400, "bad_policy",
                    "规则「" + name + "」必须至少写 metric 或 dataset 之一");
        }
        RuleBasedPolicy.Effect effect;
        String eff = req.effect() == null ? "" : req.effect().trim().toLowerCase();
        switch (eff) {
            case "allow" -> effect = RuleBasedPolicy.Effect.ALLOW;
            case "deny" -> effect = RuleBasedPolicy.Effect.DENY;
            default -> throw new RequestValidationException(400, "bad_policy",
                    "规则「" + name + "」的 effect 只能是 allow 或 deny");
        }
        List<RuleBasedPolicy.RowFilter> rows = null;
        if (req.rows() != null) {
            if (req.rows().isEmpty()) {
                throw new RequestValidationException(400, "bad_policy",
                        "规则「" + name + "」的 rows 是空数组 —— 要看全部请不传 rows");
            }
            rows = new ArrayList<>();
            for (PolicyRuleSaveRequest.RowDraft d : req.rows()) {
                if (d == null || d.field() == null || d.field().isBlank()) {
                    throw new RequestValidationException(400, "bad_policy",
                            "规则「" + name + "」的 rows 有一项缺 field");
                }
                Filter.Operator op;
                try {
                    op = Filter.Operator.valueOf(
                            (d.operator() == null ? "" : d.operator()).trim()
                                    .toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    throw new RequestValidationException(400, "bad_policy",
                            "规则「" + name + "」的 rows 里「" + d.field()
                                    + "」的 operator 不认识");
                }
                try {
                    rows.add(new RuleBasedPolicy.RowFilter(d.field(), op, d.value()));
                } catch (IllegalArgumentException e) {
                    throw new RequestValidationException(400, "bad_policy",
                            "规则「" + name + "」：" + e.getMessage());
                }
            }
        }
        Set<String> mask = new LinkedHashSet<>();
        if (req.mask() != null) {
            for (String m : req.mask()) {
                if (m != null && !m.isBlank()) {
                    mask.add(m.trim());
                }
            }
        }
        try {
            return new RuleBasedPolicy.Rule(name, roles, metric, dataset, effect, rows, mask);
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_policy", e.getMessage());
        }
    }

}
