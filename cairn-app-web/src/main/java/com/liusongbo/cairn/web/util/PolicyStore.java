package com.liusongbo.cairn.web.util;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.web.entity.CairnAccessPolicy;
import com.liusongbo.cairn.web.entity.CairnPolicyRule;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限策略的持久化形态：元数据单行（{@code cairn_access_policy}）+ 规则行
 * （{@code cairn_policy_rule}），运行时按 position 顺序编译成
 * {@link RuleBasedPolicy}。
 *
 * <h2>为什么规则拆表</h2>
 *
 * <p>一份 YAML 维护几十条规则时，改一条要重写整份文档，并发编辑冲突面大，
 * 也没法按规则检索。拆行后每条规则独立增删改，运行时语义不变
 * （仍然按顺序匹配、第一条命中生效）。YAML 退化为导入/导出的交换格式。
 *
 * <h2>老库迁移</h2>
 *
 * <p>规则表为空而旧 {@code doc} 非空时，读取路径会自动把 doc 解析出的规则
 * 落成规则行（幂等）。之后以规则表为准；doc 列只保留最近一次导入/导出的快照。
 */
public final class PolicyStore {

    private static final int POLICY_SINGLETON_ID = 1;
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    /** position 间隔：中间插入不必重排全部行。 */
    public static final int POSITION_GAP = 1000;

    private PolicyStore() {
    }

    // ────────────────────────────────────────────────────────
    // 读
    // ────────────────────────────────────────────────────────

    /** 当前策略元数据。从未配置过时返回空文档 + rev 0。 */
    public static CairnSeed.PolicyDoc currentMeta(CairnAccessPolicyMapper metaMapper) {
        CairnAccessPolicy row = metaMapper.selectById(POLICY_SINGLETON_ID);
        if (row == null) {
            return new CairnSeed.PolicyDoc("", 0, null, null);
        }
        return new CairnSeed.PolicyDoc(docOf(row), row.getRev() == null ? 0 : row.getRev(),
                row.getUpdatedBy(), row.getUpdatedAt());
    }

    /** 按 position 排序的全部规则行。 */
    public static List<CairnPolicyRule> listRules(CairnPolicyRuleMapper ruleMapper) {
        return ruleMapper.selectList(new LambdaQueryWrapper<CairnPolicyRule>()
                .orderByAsc(CairnPolicyRule::getPosition)
                .orderByAsc(CairnPolicyRule::getId));
    }

    /**
     * 编译当前策略。
     *
     * <p>规则表为空而旧 doc 非空时，自动把 doc 迁进规则表并补上 fallback，
     * 返回解析结果；从未配置过返回全拒（{@link RuleBasedPolicy#empty()}）。
     *
     * @throws PolicyLoader.PolicyFormatException 库里的数据解析不了
     */
    public static RuleBasedPolicy load(CairnAccessPolicyMapper metaMapper,
                                       CairnPolicyRuleMapper ruleMapper) {
        migrateLegacyDocIfNeeded(metaMapper, ruleMapper);
        return compile(metaMapper, ruleMapper);
    }

    /** 不触发迁移，只按当前规则表 + 元数据编译。 */
    public static RuleBasedPolicy compile(CairnAccessPolicyMapper metaMapper,
                                          CairnPolicyRuleMapper ruleMapper) {
        CairnAccessPolicy meta = metaMapper.selectById(POLICY_SINGLETON_ID);
        RuleBasedPolicy.Default fallback = parseFallback(meta == null ? null : meta.getFallback());
        List<CairnPolicyRule> rows = listRules(ruleMapper);
        if (rows.isEmpty() && (meta == null || isBlank(meta.getDoc()))) {
            return RuleBasedPolicy.empty();
        }
        List<RuleBasedPolicy.Rule> rules = new ArrayList<>();
        for (CairnPolicyRule row : rows) {
            rules.add(toRule(row));
        }
        return new RuleBasedPolicy(rules, fallback);
    }

    /** 从未配置过：元数据为空（含 doc 为空且没有规则行）。 */
    public static boolean isConfigured(CairnAccessPolicyMapper metaMapper,
                                       CairnPolicyRuleMapper ruleMapper) {
        migrateLegacyDocIfNeeded(metaMapper, ruleMapper);
        CairnAccessPolicy meta = metaMapper.selectById(POLICY_SINGLETON_ID);
        if (meta == null) {
            return false;
        }
        if (!isBlank(meta.getDoc())) {
            return true;
        }
        // 即使没有导出快照，只要有规则行（或显式 fallback=allow）也算配置过
        if (!"deny".equalsIgnoreCase(meta.getFallback() == null ? "deny" : meta.getFallback())) {
            return true;
        }
        return !listRules(ruleMapper).isEmpty();
    }

    // ────────────────────────────────────────────────────────
    // 迁移
    // ────────────────────────────────────────────────────────

    /**
     * 老库迁移（幂等）：元数据里 doc 非空、规则表为空 → 把 doc 解析出的规则
     * 逐条插入规则表，并把 fallback 写回元数据。不修改 doc 原文与 rev。
     */
    public static void migrateLegacyDocIfNeeded(CairnAccessPolicyMapper metaMapper,
                                                CairnPolicyRuleMapper ruleMapper) {
        CairnAccessPolicy meta = metaMapper.selectById(POLICY_SINGLETON_ID);
        if (meta == null || isBlank(meta.getDoc())) {
            return;
        }
        if (!listRules(ruleMapper).isEmpty()) {
            return;
        }
        RuleBasedPolicy parsed;
        try {
            parsed = PolicyLoader.load(meta.getDoc(), "cairn_access_policy");
        } catch (PolicyLoader.PolicyFormatException e) {
            // 坏掉的旧文档保留原样，让读路径报 parseError 而不是悄悄吞掉
            return;
        }
        int pos = POSITION_GAP;
        for (var r : parsed.rules()) {
            insertRow(ruleMapper, pos, r);
            pos += POSITION_GAP;
        }
        var update = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<CairnAccessPolicy>()
                .eq(CairnAccessPolicy::getId, POLICY_SINGLETON_ID)
                .set(CairnAccessPolicy::getFallback,
                        parsed.fallback() == RuleBasedPolicy.Default.ALLOW ? "allow" : "deny");
        metaMapper.update(null, update);
    }

    // ────────────────────────────────────────────────────────
    // 写
    // ────────────────────────────────────────────────────────

    /**
     * 整份替换（YAML 导入 / 兼容旧 PUT）：写元数据（doc/fallback/rev/updatedBy/updatedAt）
     * 并重建规则行。调用方负责先校验策略文档与乐观锁。
     */
    public static void replaceAll(CairnAccessPolicyMapper metaMapper,
                                  CairnPolicyRuleMapper ruleMapper,
                                  String doc, RuleBasedPolicy parsed,
                                  int expectedRev, int nextRev, String by, java.time.Instant now) {
        CairnAccessPolicy existing = metaMapper.selectById(POLICY_SINGLETON_ID);
        String fallback = parsed.fallback() == RuleBasedPolicy.Default.ALLOW ? "allow" : "deny";
        if (existing == null) {
            CairnAccessPolicy row = new CairnAccessPolicy();
            row.setId(POLICY_SINGLETON_ID);
            row.setDoc(doc);
            row.setFallback(fallback);
            row.setRev(nextRev);
            row.setUpdatedBy(by);
            row.setUpdatedAt(now);
            metaMapper.insert(row);
        } else {
            metaMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<CairnAccessPolicy>()
                            .eq(CairnAccessPolicy::getId, POLICY_SINGLETON_ID)
                            .eq(CairnAccessPolicy::getRev, expectedRev)
                            .set(CairnAccessPolicy::getDoc, doc)
                            .set(CairnAccessPolicy::getFallback, fallback)
                            .set(CairnAccessPolicy::getRev, nextRev)
                            .set(CairnAccessPolicy::getUpdatedBy, by)
                            .set(CairnAccessPolicy::getUpdatedAt, now));
        }
        ruleMapper.delete(new LambdaQueryWrapper<CairnPolicyRule>());
        int pos = POSITION_GAP;
        for (var r : parsed.rules()) {
            insertRow(ruleMapper, pos, r);
            pos += POSITION_GAP;
        }
    }

    /** 元数据乐观锁推进（规则行被单独增删改后调用）。0 行 = 冲突，由调用方处理。 */
    public static int bumpRev(CairnAccessPolicyMapper metaMapper, String docSnapshot,
                              String fallback, int expectedRev, int nextRev,
                              String by, java.time.Instant now) {
        CairnAccessPolicy existing = metaMapper.selectById(POLICY_SINGLETON_ID);
        if (existing == null) {
            CairnAccessPolicy row = new CairnAccessPolicy();
            row.setId(POLICY_SINGLETON_ID);
            row.setDoc(docSnapshot == null ? "" : docSnapshot);
            row.setFallback(fallback);
            row.setRev(nextRev);
            row.setUpdatedBy(by);
            row.setUpdatedAt(now);
            metaMapper.insert(row);
            return 1;
        }
        return metaMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<CairnAccessPolicy>()
                        .eq(CairnAccessPolicy::getId, POLICY_SINGLETON_ID)
                        .eq(CairnAccessPolicy::getRev, expectedRev)
                        .set(CairnAccessPolicy::getDoc, docSnapshot == null ? "" : docSnapshot)
                        .set(CairnAccessPolicy::getFallback, fallback)
                        .set(CairnAccessPolicy::getRev, nextRev)
                        .set(CairnAccessPolicy::getUpdatedBy, by)
                        .set(CairnAccessPolicy::getUpdatedAt, now));
    }

    /** 写一条规则行（实体）。 */
    public static CairnPolicyRule insertRow(CairnPolicyRuleMapper ruleMapper, int position,
                                            RuleBasedPolicy.Rule r) {
        CairnPolicyRule row = toRow(position, r);
        ruleMapper.insert(row);
        return row;
    }

    public static CairnPolicyRule toRow(int position, RuleBasedPolicy.Rule r) {
        CairnPolicyRule row = new CairnPolicyRule();
        row.setPosition(position);
        row.setName(r.name());
        row.setRolesJson(JSON.writeValueAsString(sorted(r.roles())));
        row.setMetric(r.metric());
        row.setDataset(r.dataset());
        row.setEffect(r.effect().name().toLowerCase());
        if (r.rows() != null) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (var rf : r.rows()) {
                Map<String, Object> o = new java.util.LinkedHashMap<>();
                o.put("field", rf.field());
                o.put("operator", rf.operator().name());
                if (rf.value() != null) {
                    o.put("value", rf.value());
                }
                rows.add(o);
            }
            row.setRowsJson(JSON.writeValueAsString(rows));
        }
        if (!r.mask().isEmpty()) {
            row.setMaskJson(JSON.writeValueAsString(sorted(r.mask())));
        }
        return row;
    }

    // ────────────────────────────────────────────────────────
    // 行 ↔ 领域对象
    // ────────────────────────────────────────────────────────

    /** 把一条规则行转成引擎的 {@link RuleBasedPolicy.Rule}。 */
    public static RuleBasedPolicy.Rule toRule(CairnPolicyRule row) {
        String where = "规则「" + row.getName() + "」";
        Set<String> roles = readStringSet(row.getRolesJson());
        RuleBasedPolicy.Effect effect;
        String eff = row.getEffect() == null ? "" : row.getEffect().trim().toLowerCase();
        switch (eff) {
            case "allow" -> effect = RuleBasedPolicy.Effect.ALLOW;
            case "deny" -> effect = RuleBasedPolicy.Effect.DENY;
            default -> throw new PolicyLoader.PolicyFormatException(
                    where + " 的 effect 只能是 allow 或 deny，实际是「" + row.getEffect() + "」");
        }
        if (isBlank(row.getMetric()) && isBlank(row.getDataset())) {
            throw new PolicyLoader.PolicyFormatException(
                    where + " 必须至少写 metric 或 dataset 之一");
        }
        List<RuleBasedPolicy.RowFilter> rows = readRows(row.getRowsJson(), where);
        Set<String> mask = readStringSet(row.getMaskJson());
        try {
            return new RuleBasedPolicy.Rule(row.getName(), roles,
                    isBlank(row.getMetric()) ? null : row.getMetric().trim(),
                    isBlank(row.getDataset()) ? null : row.getDataset().trim(),
                    effect, rows, mask);
        } catch (IllegalArgumentException e) {
            throw new PolicyLoader.PolicyFormatException(where + "：" + e.getMessage());
        }
    }

    /** 把一份解析好的策略对象序列化成 YAML 文档（导出/兼容 doc 字段）。 */
    public static String renderDoc(RuleBasedPolicy policy) {
        return com.liusongbo.cairn.spec.ossie.ModelDocumentTree.write(
                JSON.valueToTree(policy.toMap()));
    }

    /** 把单条规则转成 `toMap` 同形状的 Map（带 id/position 由调用方补）。 */
    public static Map<String, Object> ruleMap(CairnPolicyRule row) {
        var r = toRule(row);
        Map<String, Object> o = new java.util.LinkedHashMap<>();
        o.put("name", r.name());
        o.put("roles", sorted(r.roles()));
        o.put("effect", r.effect().name().toLowerCase());
        if (r.metric() != null) {
            o.put("metric", r.metric());
        }
        if (r.dataset() != null) {
            o.put("dataset", r.dataset());
        }
        if (r.rows() != null) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (var rf : r.rows()) {
                Map<String, Object> rowMap = new java.util.LinkedHashMap<>();
                rowMap.put("field", rf.field());
                rowMap.put("operator", rf.operator().name());
                if (rf.value() != null) {
                    rowMap.put("value", rf.value());
                }
                rows.add(rowMap);
            }
            o.put("rows", rows);
        }
        if (!r.mask().isEmpty()) {
            o.put("mask", sorted(r.mask()));
        }
        return o;
    }

    // ────────────────────────────────────────────────────────
    // 内部
    // ────────────────────────────────────────────────────────

    private static List<String> sorted(Set<String> values) {
        List<String> out = new ArrayList<>(values);
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static Set<String> readStringSet(String json) {
        if (isBlank(json)) {
            return Set.of();
        }
        try {
            JsonNode node = JSON.readTree(json);
            Set<String> out = new LinkedHashSet<>();
            if (node != null && node.isArray()) {
                for (JsonNode x : node) {
                    if (!x.isNull() && !x.asText().isBlank()) {
                        out.add(x.asText().trim());
                    }
                }
            }
            return out;
        } catch (RuntimeException e) {
            throw new PolicyLoader.PolicyFormatException("规则 JSON 字段解析失败：" + e.getMessage());
        }
    }

    private static List<RuleBasedPolicy.RowFilter> readRows(String json, String where) {
        if (isBlank(json)) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(json);
            if (node == null || node.isNull()) {
                return null;
            }
            if (!node.isArray()) {
                throw new PolicyLoader.PolicyFormatException(where + " 的 rows 必须是数组");
            }
            if (node.isEmpty()) {
                throw new PolicyLoader.PolicyFormatException(
                        where + " 的 rows 是空数组 —— 要看全部请省略 rows，"
                                + "要看不到请用 effect: deny");
            }
            List<RuleBasedPolicy.RowFilter> out = new ArrayList<>();
            for (JsonNode n : node) {
                if (!n.isObject()) {
                    throw new PolicyLoader.PolicyFormatException(
                            where + " 的 rows 每项必须是对象");
                }
                String field = text(n, "field");
                String opText = text(n, "operator");
                if (field == null || field.isBlank()) {
                    throw new PolicyLoader.PolicyFormatException(where + " 的 rows 有一项缺 field");
                }
                if (opText == null) {
                    throw new PolicyLoader.PolicyFormatException(
                            where + " 的 rows 里「" + field + "」缺 operator");
                }
                com.liusongbo.cairn.spec.ir.Filter.Operator op;
                try {
                    op = com.liusongbo.cairn.spec.ir.Filter.Operator.valueOf(
                            opText.trim().toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    throw new PolicyLoader.PolicyFormatException(
                            where + " 的 rows 里「" + field + "」的 operator「" + opText
                                    + "」不认识");
                }
                JsonNode v = n.get("value");
                String value = v == null || v.isNull() ? null : v.asText();
                try {
                    out.add(new RuleBasedPolicy.RowFilter(field, op, value));
                } catch (IllegalArgumentException e) {
                    throw new PolicyLoader.PolicyFormatException(where + "：" + e.getMessage());
                }
            }
            return out;
        } catch (PolicyLoader.PolicyFormatException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new PolicyLoader.PolicyFormatException(
                    where + " 的 rows JSON 解析失败：" + e.getMessage());
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String docOf(CairnAccessPolicy row) {
        return row.getDoc() == null ? "" : row.getDoc();
    }

    private static RuleBasedPolicy.Default parseFallback(String fallback) {
        if (fallback == null || fallback.isBlank()) {
            return RuleBasedPolicy.Default.DENY;
        }
        String s = fallback.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (s) {
            case "allow" -> RuleBasedPolicy.Default.ALLOW;
            case "deny" -> RuleBasedPolicy.Default.DENY;
            default -> throw new PolicyLoader.PolicyFormatException(
                    "default 只能是 allow 或 deny，实际是「" + fallback + "」");
        };
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
