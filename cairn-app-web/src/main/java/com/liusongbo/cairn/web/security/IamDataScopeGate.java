package com.liusongbo.cairn.web.security;

import com.liusongboyy.iam.client.IamDataScopeClient;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * IAM DATA 权限维度桥接（阶段 4，默认关闭）。
 *
 * <h2>它做什么</h2>
 *
 * <p>当 {@code cairn.iam.data-sources} 把某个模型数据集映射到 IAM 维度码
 * （如 {@code orders: order.data.orgScope}）时，每次查询前向 IAM 问
 * 「当前用户在这个维度下的可见范围」（{@code field/operator/values}），
 * 再把这个范围作为行级条件施加到该数据集上：
 *
 * <ul>
 *   <li>{@code starts_with} → {@link Filter.Operator#STARTS_WITH}（多值成列表 → OR）</li>
 *   <li>{@code eq} → {@link Filter.Operator#EQ}（单值）</li>
 *   <li>{@code in} → {@link Filter.Operator#IN}（列表）</li>
 * </ul>
 *
 * <h2>fail-closed</h2>
 *
 * <p>IAM 返回 403（用户不持有该维度 / 没有组织）、超时、结构异常、或模型里
 * 找不到 IAM 返回的字段时，**一律拒绝本次查询**（403 {@code scope_denied}），
 * 绝不当作「无限制」放行。这是 IAM {@code IamDataScopeClient} 的契约，
 * 桥接层不做任何降级。
 *
 * <h2>两种闸门</h2>
 *
 * <ul>
 *   <li><b>QueryGate</b>（编译/执行前）：只要请求涉及映射了维度的数据集，
 *       就先问 IAM；失败立即 403，不进入编译。</li>
 *   <li><b>AccessPolicy 包装</b>：把 IAM 范围与现有策略的 RowScope 取交集
 *       （AND）—— 两者都必须满足。IAM 在查询期失败时包装层返回 Denied
 *       （query 前闸门已先拦住；这里兜住 /compile 以外的直接调用路径）。</li>
 * </ul>
 *
 * <p>不依赖 Spring Web：纯 Java 类，配置装配在 {@code CairnIamConfig} 里完成。
 */
public final class IamDataScopeGate implements QueryGate {

    private static final Logger log = LoggerFactory.getLogger(IamDataScopeGate.class);

    private final IamDataScopeClient client;
    /** 数据集名 → IAM 维度码。 */
    private final Map<String, String> dataSources;

    public IamDataScopeGate(IamDataScopeClient client, Map<String, String> dataSources) {
        this.client = client;
        this.dataSources = dataSources == null ? Map.of() : Map.copyOf(dataSources);
    }

    public boolean active() {
        return client != null && !dataSources.isEmpty();
    }

    /**
     * 决定本次查询涉及哪些映射了 IAM 维度的数据集：指标所属表、分组维度所在表、
     * 筛选字段所在表。**只看查询直接提到的表**；join 带进来的表由 AccessPolicy
     * 包装层在编译时按实际触及的表补上。
     */
    Set<String> mappedDatasetsTouched(SemanticModel model, MetricQuery query) {
        Set<String> touched = new LinkedHashSet<>();
        for (String metricName : query.metrics()) {
            Metric m = model.metric(metricName).orElse(null);
            if (m == null) continue;
            for (String ds : datasetsReadBy(model, m)) {
                if (dataSources.containsKey(ds)) touched.add(ds);
            }
        }
        for (String ref : query.groupBy()) {
            String ds = datasetOf(model, ref);
            if (ds != null && dataSources.containsKey(ds)) touched.add(ds);
        }
        for (Filter f : query.filters()) {
            String ds = datasetOf(model, f.field());
            if (ds != null && dataSources.containsKey(ds)) touched.add(ds);
        }
        return touched;
    }

    @Override
    public ObjectNode check(SemanticModel model, MetricQuery query, Principal who) {
        if (!active()) {
            return null;
        }
        Set<String> touched = mappedDatasetsTouched(model, query);
        if (touched.isEmpty()) {
            return null;
        }
        for (String ds : touched) {
            String dimension = dataSources.get(ds);
            try {
                ScopeFilter scope = resolveScope(model, ds, dimension, who);
                if (scope == null) {
                    return deny("数据维度 " + dimension + " 的范围无法映射到模型字段", ds);
                }
            } catch (RuntimeException e) {
                log.warn("IAM 数据范围校验失败（拒绝查询）：dimension={} user={} err={}",
                        dimension, who.userId(), e.getMessage());
                return deny("无法确定你在数据维度「" + dimension + "」下的可见范围，查询被拒绝", ds);
            }
        }
        return null;
    }

    /**
     * 把 IAM DATA 范围包装到策略上：对映射了维度的数据集，把 IAM 范围与
     * 原策略的 RowScope 取交集。
     */
    public UnaryOperator<AccessPolicy> decorate() {
        return base -> new ScopedPolicy(base, this);
    }

    /** 一次 IAM 范围解析结果。 */
    private record ScopeFilter(String dataset, String field, Filter filter) {
    }

    /**
     * 问 IAM 并转成 Filter。失败抛异常（由调用方转成拒绝）。
     */
    private ScopeFilter resolveScope(SemanticModel model, String dataset, String dimension,
                                     Principal who) {
        var scope = client.scope(dimension, who.userId());
        Dataset ds = model.dataset(dataset).orElse(null);
        if (ds == null) {
            throw new IllegalStateException("模型里没有数据集：" + dataset);
        }
        Field field = findField(ds, scope.field());
        if (field == null) {
            throw new IllegalStateException("数据集中找不到 IAM 返回的字段「"
                    + scope.field() + "」：" + dataset);
        }
        String ref = dataset + "." + field.name();
        String op = scope.operator() == null ? "" : scope.operator().trim().toLowerCase(java.util.Locale.ROOT);
        List<String> values = scope.values();
        if (values == null || values.isEmpty()) {
            // 客户端已经把空范围转成异常；这里是第二道防线
            throw new IllegalStateException("IAM 返回了空的数据范围");
        }
        Filter filter = switch (op) {
            case "starts_with" -> new Filter(ref, Filter.Operator.STARTS_WITH, new Filter.Value.List(
                    values.stream().map(v -> (Filter.Value) Filter.Value.text(v)).toList()));
            case "eq" -> {
                if (values.size() != 1) {
                    throw new IllegalStateException("eq 范围只能有一个值，实际 " + values.size());
                }
                yield new Filter(ref, Filter.Operator.EQ, Filter.Value.text(values.get(0)));
            }
            case "in" -> new Filter(ref, Filter.Operator.IN, new Filter.Value.List(
                    values.stream().map(v -> (Filter.Value) Filter.Value.text(v)).toList()));
            default -> throw new IllegalStateException("不支持的 IAM 数据范围操作符：" + scope.operator());
        };
        return new ScopeFilter(dataset, ref, filter);
    }

    /** 字段匹配：先按字段名，再按表达式（业务库列名，如 org_code_path）。 */
    private static Field findField(Dataset ds, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String wanted = name.trim();
        int dot = wanted.lastIndexOf('.');
        if (dot >= 0 && dot < wanted.length() - 1) {
            wanted = wanted.substring(dot + 1);
        }
        for (Field f : ds.fields()) {
            if (f.name().equals(wanted)) {
                return f;
            }
        }
        for (Field f : ds.fields()) {
            if (f.expression() != null && f.expression().trim().equalsIgnoreCase(wanted)) {
                return f;
            }
        }
        return null;
    }

    private static String datasetOf(SemanticModel model, String ref) {
        var lookup = model.lookupField(ref);
        return lookup instanceof SemanticModel.FieldLookup.Found f ? f.dataset() : null;
    }

    /** 指标表达式引用的数据集（与 Cairn.metricsReading 同一判据）。 */
    private static Set<String> datasetsReadBy(SemanticModel model, Metric m) {
        Set<String> out = new LinkedHashSet<>();
        if (m.isDatasetScoped() && m.owner() != null) {
            out.add(m.owner());
            return out;
        }
        if (m.expression() != null) {
            out.addAll(com.liusongbo.cairn.spec.model.ExpressionInspector
                    .referencedDatasets(m.expression(), model.datasets().keySet()));
        }
        return out;
    }

    /** 与 CairnQueryService.error 同一个 JSON 形状（status/code/message/details）。 */
    private static ObjectNode deny(String message, String dataset) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("status", "error");
        out.put("code", "scope_denied");
        out.put("message", message);
        var details = out.putObject("details");
        details.put("reason", "SCOPE_DENIED");
        details.putArray("related").add(dataset);
        return out;
    }

    /** 包装后的策略：IAM 映射数据集上把 IAM 范围与原策略取交集。 */
    private static final class ScopedPolicy implements AccessPolicy {
        private final AccessPolicy base;
        private final IamDataScopeGate gate;

        ScopedPolicy(AccessPolicy base, IamDataScopeGate gate) {
            this.base = base;
            this.gate = gate;
        }

        @Override
        public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
            return base.canUseMetric(p, m, metric);
        }

        @Override
        public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
            return base.canUseDataset(p, m, d);
        }

        @Override
        public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
            RowScope baseScope = base.rowScope(p, m, d);
            return intersectWithIam(p, m, d, baseScope);
        }

        @Override
        public RowScope rowScope(Principal p, SemanticModel m, Dataset d, MetricContext ctx) {
            RowScope baseScope = base.rowScope(p, m, d, ctx);
            return intersectWithIam(p, m, d, baseScope);
        }

        @Override
        public Set<String> maskedFields(Principal p, SemanticModel m, Dataset d) {
            return base.maskedFields(p, m, d);
        }

        @Override
        public Set<String> maskedFields(Principal p, SemanticModel m, Dataset d, MetricContext ctx) {
            return base.maskedFields(p, m, d, ctx);
        }

        private RowScope intersectWithIam(Principal p, SemanticModel m, Dataset d, RowScope baseScope) {
            String dimension = gate.dataSources.get(d.name());
            if (dimension == null || !gate.active()) {
                return baseScope;
            }
            if (baseScope.deniesEverything()) {
                return baseScope;
            }
            ScopeFilter iam;
            try {
                iam = gate.resolveScope(m, d.name(), dimension, p);
            } catch (RuntimeException e) {
                // fail-closed：取不到 IAM 范围 → 一行都看不到
                log.warn("IAM 数据范围不可用，按拒绝处理：dataset={} dimension={} user={} err={}",
                        d.name(), dimension, p.userId(), e.getMessage());
                return new RowScope.Denied();
            }
            if (iam == null) {
                return new RowScope.Denied();
            }
            if (baseScope instanceof RowScope.Unrestricted) {
                return new RowScope.Restricted(List.of(iam.filter()));
            }
            List<Filter> merged = new ArrayList<>(((RowScope.Restricted) baseScope).filters());
            merged.add(iam.filter());
            return new RowScope.Restricted(merged);
        }
    }
}
