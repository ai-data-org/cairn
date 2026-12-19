package com.liusongbo.cairn.spec.auth;

import com.liusongbo.cairn.spec.ir.Filter;
import tools.jackson.databind.JsonNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 把一份策略文档（YAML / JSON）解析成 {@link RuleBasedPolicy}。
 *
 * <h2>文档形状</h2>
 *
 * <pre>
 * default: deny            # 省略时也是 deny
 * rules:
 *   - name: 华东销售只看华东
 *     roles: [sales]       # 省略 = 所有人
 *     dataset: customers
 *     effect: allow        # allow | deny
 *     rows:
 *       - field: customers.region
 *         operator: EQ
 *         value: $attr.region      # 从主体属性取
 *
 *   - name: 毛利率只对总监
 *     roles: [director]
 *     metric: margin
 *     effect: allow
 *
 *   - name: 成本列脱敏
 *     dataset: products
 *     effect: allow
 *     mask: [products.cost]
 * </pre>
 *
 * <h2>报错要指到行</h2>
 *
 * <p>策略写错的后果是「有人看不到数据」或更糟「有人看到不该看的」。
 * 笼统地说「策略格式错误」会让运维去猜。这里每一条错误都带上
 * 规则名与字段名。
 */
public final class PolicyLoader {

    private static final ObjectMapper YAML = YAMLMapper.builder().build();
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private PolicyLoader() {
    }

    /** 解析失败。带规则名，便于定位。 */
    public static final class PolicyFormatException extends RuntimeException {
        public PolicyFormatException(String message) {
            super(message);
        }
    }

    public static RuleBasedPolicy load(String doc, String sourceName) {
        if (doc == null || doc.isBlank()) {
            throw new PolicyFormatException("策略文档为空（" + sourceName + "）");
        }
        JsonNode root;
        try {
            String trimmed = doc.trim();
            root = trimmed.startsWith("{") ? JSON.readTree(trimmed) : YAML.readTree(trimmed);
        } catch (JacksonException e) {
            throw new PolicyFormatException(
                    "策略文档解析失败（" + sourceName + "）：" + e.getMessage());
        }
        if (root == null || root.isNull()) {
            throw new PolicyFormatException("策略文档为空（" + sourceName + "）");
        }
        return fromTree(root, sourceName);
    }

    public static RuleBasedPolicy load(InputStream in, String sourceName) throws IOException {
        return load(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                sourceName);
    }

    private static RuleBasedPolicy fromTree(JsonNode root, String sourceName) {
        if (!root.isObject()) {
            throw new PolicyFormatException(
                    "策略文档顶层必须是对象（含 default / rules），实际是 " + root.getNodeType());
        }

        RuleBasedPolicy.Default fallback = RuleBasedPolicy.Default.DENY;
        JsonNode def = root.get("default");
        if (def != null && !def.isNull()) {
            String s = def.asText("").trim().toLowerCase(java.util.Locale.ROOT);
            fallback = switch (s) {
                case "allow" -> RuleBasedPolicy.Default.ALLOW;
                case "deny" -> RuleBasedPolicy.Default.DENY;
                default -> throw new PolicyFormatException(
                        "default 只能是 allow 或 deny，实际是「" + s + "」（" + sourceName + "）");
            };
        }

        JsonNode rulesNode = root.get("rules");
        List<RuleBasedPolicy.Rule> rules = new ArrayList<>();
        if (rulesNode != null && !rulesNode.isNull()) {
            if (!rulesNode.isArray()) {
                throw new PolicyFormatException("rules 必须是数组（" + sourceName + "）");
            }
            int i = 0;
            for (JsonNode r : rulesNode) {
                rules.add(parseRule(r, i, sourceName));
                i++;
            }
        }
        return new RuleBasedPolicy(rules, fallback);
    }

    private static RuleBasedPolicy.Rule parseRule(JsonNode n, int index, String sourceName) {
        String where = "第 " + (index + 1) + " 条规则";
        if (!n.isObject()) {
            throw new PolicyFormatException(where + "必须是对象（" + sourceName + "）");
        }

        String name = text(n, "name");
        if (name == null || name.isBlank()) {
            // 没名字的规则在审计里无法引用 —— 强制要求
            throw new PolicyFormatException(
                    where + "缺 name —— 审计与界面要靠它说明「为什么放行/拒绝」（"
                            + sourceName + "）");
        }
        where = "规则「" + name + "」";

        Set<String> roles = strings(n.get("roles"));
        String metric = text(n, "metric");
        String dataset = text(n, "dataset");

        String effectText = text(n, "effect");
        if (effectText == null) {
            throw new PolicyFormatException(where + " 缺 effect（allow 或 deny）（" + sourceName + "）");
        }
        RuleBasedPolicy.Effect effect = switch (effectText.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "allow" -> RuleBasedPolicy.Effect.ALLOW;
            case "deny" -> RuleBasedPolicy.Effect.DENY;
            default -> throw new PolicyFormatException(
                    where + " 的 effect 只能是 allow 或 deny，实际是「" + effectText + "」（"
                            + sourceName + "）");
        };

        if (metric == null && dataset == null) {
            // 两者都不写的规则会匹配所有资源 —— 那几乎肯定是笔误，
            // 而它的后果是「全放行」或「全拒绝」，两个都不该被静默接受。
            throw new PolicyFormatException(
                    where + " 必须至少写 metric 或 dataset 之一 —— "
                            + "两者都不写会匹配所有资源，那多半是笔误（" + sourceName + "）");
        }

        List<RuleBasedPolicy.RowFilter> rows = null;
        JsonNode rowsNode = n.get("rows");
        if (rowsNode != null && !rowsNode.isNull()) {
            if (!rowsNode.isArray()) {
                throw new PolicyFormatException(where + " 的 rows 必须是数组（" + sourceName + "）");
            }
            if (rowsNode.isEmpty()) {
                throw new PolicyFormatException(
                        where + " 的 rows 是空数组 —— 要看全部请省略 rows，"
                                + "要看不到请用 effect: deny（" + sourceName + "）");
            }
            rows = new ArrayList<>();
            for (JsonNode r : rowsNode) {
                rows.add(parseRowFilter(r, where, sourceName));
            }
        }

        Set<String> mask = strings(n.get("mask"));

        try {
            return new RuleBasedPolicy.Rule(name, roles, metric, dataset, effect, rows, mask);
        } catch (IllegalArgumentException e) {
            throw new PolicyFormatException(where + "：" + e.getMessage() + "（" + sourceName + "）");
        }
    }

    private static RuleBasedPolicy.RowFilter parseRowFilter(JsonNode n, String where,
                                                            String sourceName) {
        if (!n.isObject()) {
            throw new PolicyFormatException(where + " 的 rows 每项必须是对象（" + sourceName + "）");
        }
        String field = text(n, "field");
        if (field == null || field.isBlank()) {
            throw new PolicyFormatException(where + " 的 rows 有一项缺 field（" + sourceName + "）");
        }
        String opText = text(n, "operator");
        if (opText == null) {
            throw new PolicyFormatException(
                    where + " 的 rows 里「" + field + "」缺 operator（" + sourceName + "）");
        }
        Filter.Operator op;
        try {
            op = Filter.Operator.valueOf(opText.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new PolicyFormatException(
                    where + " 的 rows 里「" + field + "」的 operator「" + opText
                            + "」不认识。可用：EQ NE GT GTE LT LTE IN NOT_IN IS_NULL STARTS_WITH（"
                            + sourceName + "）");
        }
        JsonNode v = n.get("value");
        String value = v == null || v.isNull() ? null : v.asText();
        try {
            return new RuleBasedPolicy.RowFilter(field, op, value);
        } catch (IllegalArgumentException e) {
            throw new PolicyFormatException(where + "：" + e.getMessage() + "（" + sourceName + "）");
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static Set<String> strings(JsonNode n) {
        if (n == null || n.isNull()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        if (n.isArray()) {
            for (JsonNode x : n) {
                if (!x.isNull() && !x.asText().isBlank()) {
                    out.add(x.asText().trim());
                }
            }
        } else if (!n.asText().isBlank()) {
            // 允许写成单个字符串，省得为一项也写方括号
            for (String s : n.asText().split(",")) {
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }
}
