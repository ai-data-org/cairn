package com.liusongbo.cairn.spec.auth;

import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 声明式权限策略。
 *
 * <h2>这组测试守的是「不能越权」</h2>
 *
 * <p>策略的错误分两类，危险程度完全不同：
 *
 * <ul>
 *   <li><b>多拒</b> —— 用户看不到数据，会来问，运维去修。可见、可恢复</li>
 *   <li><b>多放</b> —— 用户看到了不该看的，而且**没人知道**。不可见</li>
 * </ul>
 *
 * <p>所以边界都往「拒」的方向测：属性缺失、规则没命中、字段拼错，
 * 每一条都必须落到 Denied。
 */
@DisplayName("声明式权限策略")
class RuleBasedPolicyTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: sec
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                  - name: cost
                    expression: {sql: cost}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
                  - name: margin
                    expression: {sql: SUM(amount - cost)}
                    datatype: Decimal
              - name: customers
                source: dw.customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
            """;

    private SemanticModel model;

    @BeforeEach
    void setUp() throws Exception {
        model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<sec>");
    }

    private Dataset ds(String name) {
        return model.dataset(name).orElseThrow();
    }

    private Metric metric(String name) {
        return model.metric(name).orElseThrow();
    }

    private static Principal sales(String region) {
        return new Principal("alice", Set.of("sales"), Map.of("region", region));
    }

    private static Principal director() {
        return new Principal("bob", Set.of("director"), Map.of());
    }

    private static RuleBasedPolicy policy(String yaml) {
        return PolicyLoader.load(yaml, "<test>");
    }

    // ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("默认拒绝")
    class Defaults {

        @Test
        @DisplayName("空策略 → 全拒，不是全放")
        void emptyPolicyDeniesAll() {
            var p = RuleBasedPolicy.empty();

            assertThat(p.canUseMetric(sales("华东"), model, metric("revenue")))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
            assertThat(p.canUseDataset(sales("华东"), model, ds("orders")))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
            assertThat(p.rowScope(sales("华东"), model, ds("orders")).deniesEverything())
                    .as("没规则时行级也必须是 Denied —— 否则「对象级允许、行级忘了配」"
                            + "会变成全表可见")
                    .isTrue();
        }

        @Test
        @DisplayName("没有规则命中 → 拒绝，并说明原因")
        void noMatchExplains() {
            var p = policy("""
                    rules:
                      - name: 只给财务
                        roles: [finance]
                        dataset: orders
                        effect: allow
                    """);

            assertThat(p.canUseDataset(sales("华东"), model, ds("orders")))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
            assertThat(p.explain(sales("华东"), null, "orders"))
                    .contains("没有任何规则匹配")
                    .contains("默认拒绝");
        }

        @Test
        @DisplayName("default: allow 必须显式写")
        void explicitAllowAll() {
            var p = policy("""
                    default: allow
                    rules: []
                    """);

            assertThat(p.canUseDataset(sales("华东"), model, ds("orders")))
                    .isEqualTo(AccessPolicy.Verdict.ALLOW);
            assertThat(p.rowScope(sales("华东"), model, ds("orders")))
                    .isInstanceOf(RowScope.Unrestricted.class);
        }
    }

    @Nested
    @DisplayName("角色匹配")
    class Roles {

        @Test
        @DisplayName("按角色放行；别的角色被拒")
        void byRole() {
            var p = policy("""
                    rules:
                      - name: 销售可查订单
                        roles: [sales]
                        dataset: orders
                        effect: allow
                    """);

            assertThat(p.canUseDataset(sales("华东"), model, ds("orders")))
                    .isEqualTo(AccessPolicy.Verdict.ALLOW);
            assertThat(p.canUseDataset(director(), model, ds("orders")))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
        }

        @Test
        @DisplayName("不写 roles = 所有人，包括匿名")
        void emptyRolesMeansEveryone() {
            var p = policy("""
                    rules:
                      - name: 所有人都能查客户
                        dataset: customers
                        effect: allow
                    """);

            assertThat(p.canUseDataset(Principal.anonymous(), model, ds("customers")))
                    .isEqualTo(AccessPolicy.Verdict.ALLOW);
        }
    }

    @Nested
    @DisplayName("行级过滤")
    class Rows {

        @Test
        @DisplayName("$attr 引用主体属性 → 生成 Restricted 条件")
        void attrReference() {
            var p = policy("""
                    rules:
                      - name: 只看本区域
                        roles: [sales]
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: EQ
                            value: $attr.region
                    """);

            var scope = p.rowScope(sales("华东"), model, ds("orders"));

            assertThat(scope).isInstanceOf(RowScope.Restricted.class);
            var filters = ((RowScope.Restricted) scope).filters();
            assertThat(filters).hasSize(1);
            assertThat(filters.get(0).field()).isEqualTo("orders.region");
            assertThat(filters.get(0).operator()).isEqualTo(Filter.Operator.EQ);
            assertThat(((Filter.Value.Text) filters.get(0).value()).value())
                    .isEqualTo("华东");
        }

        @Test
        @DisplayName("**属性缺失必须拒绝** —— 跳过条件等于放宽范围")
        void missingAttrDenies() {
            var p = policy("""
                    rules:
                      - name: 只看本区域
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: EQ
                            value: $attr.region
                    """);

            // 这个主体没有 region 属性
            var scope = p.rowScope(director(), model, ds("orders"));

            assertThat(scope.deniesEverything())
                    .as("属性缺失时跳过条件 = 全放行，那是静默越权")
                    .isTrue();
        }

        @Test
        @DisplayName("不写 rows = 不限（显式 Unrestricted）")
        void noRowsMeansUnrestricted() {
            var p = policy("""
                    rules:
                      - name: 全表
                        dataset: orders
                        effect: allow
                    """);

            assertThat(p.rowScope(sales("华东"), model, ds("orders")))
                    .isInstanceOf(RowScope.Unrestricted.class);
        }

        @Test
        @DisplayName("字面量值：能当数字就当数字")
        void literalNumber() {
            var p = policy("""
                    rules:
                      - name: 金额大于 100
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.amount
                            operator: GT
                            value: "100"
                    """);

            var scope = (RowScope.Restricted) p.rowScope(director(), model, ds("orders"));

            assertThat(scope.filters().get(0).value())
                    .as("字符串比较会让 amount > '100' 得到错误结果且不报错")
                    .isInstanceOf(Filter.Value.Number.class);
        }

        @Test
        @DisplayName("IS_NULL 不带值")
        void isNull() {
            var p = policy("""
                    rules:
                      - name: 只要没区域的
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: IS_NULL
                    """);

            var scope = (RowScope.Restricted) p.rowScope(director(), model, ds("orders"));
            assertThat(scope.filters().get(0).value())
                    .isInstanceOf(Filter.Value.Null.class);
        }
    }

    @Nested
    @DisplayName("IAM 数据范围对齐：多值属性 + 前缀匹配")
    class IamScope {

        private Principal withOrgPaths(String paths) {
            return new Principal("alice", Set.of("sales"),
                    paths == null ? Map.of() : Map.of("org_code_paths", paths));
        }

        @Test
        @DisplayName("IN + $attr：逗号分隔的多值拆成 Filter.Value.List")
        void inAttrSplitsOnComma() {
            var p = policy("""
                    rules:
                      - name: 只看自己组织
                        roles: [sales]
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: IN
                            value: $attr.org_code_paths
                    """);

            var scope = (RowScope.Restricted) p.rowScope(
                    withOrgPaths("/HQ/华东/, /HQ/华南/"), model, ds("orders"));
            var f = scope.filters().get(0);
            assertThat(f.operator()).isEqualTo(Filter.Operator.IN);
            assertThat(f.value()).isInstanceOf(Filter.Value.List.class);
            var list = ((Filter.Value.List) f.value()).items();
            assertThat(list).hasSize(2);
            assertThat(((Filter.Value.Text) list.get(0)).value()).isEqualTo("/HQ/华东/");
            assertThat(((Filter.Value.Text) list.get(1)).value()).isEqualTo("/HQ/华南/");
        }

        @Test
        @DisplayName("IN + $attr：单值也包成 1 元素列表（渲染器要求 IN 右边是列表）")
        void inAttrSingleValueIsList() {
            var p = policy("""
                    rules:
                      - name: 只看自己组织
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: IN
                            value: $attr.org_code_paths
                    """);

            var scope = (RowScope.Restricted) p.rowScope(
                    withOrgPaths("/HQ/华东/"), model, ds("orders"));
            var list = (Filter.Value.List) scope.filters().get(0).value();
            assertThat(list.items()).hasSize(1);
        }

        @Test
        @DisplayName("IN + $attr：属性为空串 / 全是空白 → 拒绝（空列表不能被当成不过滤）")
        void inAttrBlankDenies() {
            var p = policy("""
                    rules:
                      - name: 只看自己组织
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: IN
                            value: $attr.org_code_paths
                    """);

            assertThat(p.rowScope(withOrgPaths(""), model, ds("orders")).deniesEverything()).isTrue();
            assertThat(p.rowScope(withOrgPaths(" , , "), model, ds("orders")).deniesEverything()).isTrue();
        }

        @Test
        @DisplayName("IN + $attr：属性缺失 → 拒绝")
        void inAttrMissingDenies() {
            var p = policy("""
                    rules:
                      - name: 只看自己组织
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: IN
                            value: $attr.org_code_paths
                    """);

            assertThat(p.rowScope(withOrgPaths(null), model, ds("orders")).deniesEverything()).isTrue();
        }

        @Test
        @DisplayName("NOT_IN + $attr：同样拆成多值列表")
        void notInAttrSplitsOnComma() {
            var p = policy("""
                    rules:
                      - name: 排除自己组织
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: NOT_IN
                            value: $attr.org_code_paths
                    """);

            var scope = (RowScope.Restricted) p.rowScope(
                    withOrgPaths("/HQ/华东/,/HQ/华北/"), model, ds("orders"));
            var list = (Filter.Value.List) scope.filters().get(0).value();
            assertThat(list.items()).hasSize(2);
        }

        @Test
        @DisplayName("STARTS_WITH + $attr：单值 → 文本；多值 → 文本列表；缺失 → 拒绝")
        void startsWithAttr() {
            var p = policy("""
                    rules:
                      - name: 组织路径前缀
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: STARTS_WITH
                            value: $attr.org_code_paths
                    """);

            var single = (RowScope.Restricted) p.rowScope(
                    withOrgPaths("/HQ/华东/"), model, ds("orders"));
            assertThat(single.filters().get(0).operator()).isEqualTo(Filter.Operator.STARTS_WITH);
            assertThat(single.filters().get(0).value())
                    .isEqualTo(Filter.Value.text("/HQ/华东/"));

            var multi = (RowScope.Restricted) p.rowScope(
                    withOrgPaths("/HQ/华东/, /HQ/华南/"), model, ds("orders"));
            var list = (Filter.Value.List) multi.filters().get(0).value();
            assertThat(list.items()).hasSize(2);

            assertThat(p.rowScope(withOrgPaths(null), model, ds("orders")).deniesEverything()).isTrue();
            assertThat(p.rowScope(withOrgPaths("  "), model, ds("orders")).deniesEverything()).isTrue();
        }

        @Test
        @DisplayName("STARTS_WITH 字面量：保留原文本，即使看起来像数字")
        void startsWithLiteralStaysText() {
            var p = policy("""
                    rules:
                      - name: 前缀 12
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: STARTS_WITH
                            value: "12"
                    """);

            var scope = (RowScope.Restricted) p.rowScope(director(), model, ds("orders"));
            assertThat(scope.filters().get(0).value()).isEqualTo(Filter.Value.text("12"));
        }

        @Test
        @DisplayName("PolicyLoader 能解析小写 starts_with，文档串大小写不敏感")
        void loaderParsesStartsWith() {
            var p = policy("""
                    rules:
                      - name: 前缀
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: starts_with
                            value: /HQ/华东/
                    """);

            assertThat(p.rules().get(0).rows().get(0).operator())
                    .isEqualTo(Filter.Operator.STARTS_WITH);
        }
    }

    @Nested
    @DisplayName("按指标收窄")
    class MetricScoped {

        @Test
        @DisplayName("margin 只给总监；revenue 给所有人")
        void perMetric() {
            var p = policy("""
                    rules:
                      - name: 毛利率只给总监
                        roles: [director]
                        metric: margin
                        effect: allow
                    """);

            assertThat(p.canUseMetric(director(), model, metric("margin")))
                    .isEqualTo(AccessPolicy.Verdict.ALLOW);
            assertThat(p.canUseMetric(sales("华东"), model, metric("margin")))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
        }

        @Test
        @DisplayName("同一张表上，margin 收窄到本区域、revenue 不限 → 同时查取交集")
        void intersectWhenMultipleMetrics() {
            var p = policy("""
                    rules:
                      - name: 营收全区域
                        metric: revenue
                        dataset: orders
                        effect: allow
                      - name: 毛利只看本区域
                        metric: margin
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: EQ
                            value: $attr.region
                    """);

            var ctx = new AccessPolicy.MetricContext(
                    List.of("revenue", "margin"), Map.of());

            var scope = p.rowScope(sales("华东"), model, ds("orders"), ctx);

            assertThat(scope).as("两个指标一起查时，行必须同时满足两条规则")
                    .isInstanceOf(RowScope.Restricted.class);
        }

        @Test
        @DisplayName("按指标的 deny 规则 → 整张表拒绝")
        void metricDeny() {
            var p = policy("""
                    rules:
                      - name: 销售不许看毛利
                        roles: [sales]
                        metric: margin
                        dataset: orders
                        effect: deny
                    """);

            var ctx = new AccessPolicy.MetricContext(List.of("margin"), Map.of());
            var scope = p.rowScope(sales("华东"), model, ds("orders"), ctx);

            assertThat(scope.deniesEverything()).isTrue();
        }

        @Test
        @DisplayName("没有指标上下文时只按表匹配，不误用指标规则")
        void tableOnlyWhenNoMetrics() {
            var p = policy("""
                    rules:
                      - name: 表级
                        dataset: orders
                        effect: allow
                      - name: 指标级
                        metric: margin
                        dataset: orders
                        effect: deny
                    """);

            assertThat(p.rowScope(sales("华东"), model, ds("orders")))
                    .as("只提供维度时不该套用指标规则")
                    .isInstanceOf(RowScope.Unrestricted.class);
        }
    }

    @Nested
    @DisplayName("列级脱敏")
    class Masking {

        @Test
        @DisplayName("mask 写全名或裸名都能识别")
        void maskForms() {
            var p = policy("""
                    rules:
                      - name: 成本脱敏
                        dataset: orders
                        effect: allow
                        mask: [orders.cost]
                    """);

            assertThat(p.maskedFields(director(), model, ds("orders")))
                    .containsExactly("cost");
        }

        @Test
        @DisplayName("脱敏按指标取并集 —— 多遮一列只是被拒，少遮是越权")
        void maskUnion() {
            var p = policy("""
                    rules:
                      - name: 表级遮成本
                        dataset: orders
                        effect: allow
                        mask: [cost]
                      - name: 问毛利时遮金额
                        metric: margin
                        dataset: orders
                        effect: allow
                        mask: [amount]
                    """);

            var ctx = new AccessPolicy.MetricContext(List.of("margin"), Map.of());

            assertThat(p.maskedFields(director(), model, ds("orders"), ctx))
                    .containsExactlyInAnyOrder("cost", "amount");
        }

        @Test
        @DisplayName("被拒绝的表不需要脱敏 —— 整张表都不可见")
        void deniedTableNoMask() {
            var p = policy("""
                    rules:
                      - name: 拒绝
                        roles: [sales]
                        dataset: orders
                        effect: deny
                        mask: [cost]
                    """);

            assertThat(p.maskedFields(sales("华东"), model, ds("orders"))).isEmpty();
        }
    }

    @Nested
    @DisplayName("顺序匹配")
    class Order {

        @Test
        @DisplayName("第一条命中的生效，不是「最具体的」")
        void firstMatchWins() {
            var p = policy("""
                    rules:
                      - name: 先拒绝
                        roles: [sales]
                        dataset: orders
                        effect: deny
                      - name: 再允许
                        roles: [sales]
                        dataset: orders
                        effect: allow
                    """);

            assertThat(p.canUseDataset(sales("华东"), model, ds("orders")))
                    .as("顺序匹配可预测；「最具体优先」在某些组合下会反直觉")
                    .isEqualTo(AccessPolicy.Verdict.DENY);
        }
    }

    @Nested
    @DisplayName("解析错误要指到规则")
    class ParseErrors {

        @Test
        @DisplayName("缺 name")
        void missingName() {
            assertThatThrownBy(() -> policy("""
                    rules:
                      - dataset: orders
                        effect: allow
                    """))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("缺 name")
                    .hasMessageContaining("第 1 条");
        }

        @Test
        @DisplayName("缺 effect")
        void missingEffect() {
            assertThatThrownBy(() -> policy("""
                    rules:
                      - name: x
                        dataset: orders
                    """))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("effect");
        }

        @Test
        @DisplayName("metric 与 dataset 都不写 → 报错（会匹配所有资源）")
        void neitherMetricNorDataset() {
            assertThatThrownBy(() -> policy("""
                    rules:
                      - name: x
                        effect: allow
                    """))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("至少写 metric 或 dataset");
        }

        @Test
        @DisplayName("rows 是空数组 → 报错（要看全部请省略）")
        void emptyRows() {
            assertThatThrownBy(() -> policy("""
                    rules:
                      - name: x
                        dataset: orders
                        effect: allow
                        rows: []
                    """))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("空数组");
        }

        @Test
        @DisplayName("未知操作符")
        void unknownOperator() {
            assertThatThrownBy(() -> policy("""
                    rules:
                      - name: x
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: LIKE
                            value: 华东
                    """))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("LIKE")
                    .hasMessageContaining("可用");
        }

        @Test
        @DisplayName("default 只能是 allow / deny")
        void badDefault() {
            assertThatThrownBy(() -> policy("""
                    default: maybe
                    rules: []
                    """))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("allow 或 deny");
        }

        @Test
        @DisplayName("空文档")
        void blank() {
            assertThatThrownBy(() -> PolicyLoader.load("   ", "<t>"))
                    .isInstanceOf(PolicyLoader.PolicyFormatException.class)
                    .hasMessageContaining("为空");
        }
    }

    @Nested
    @DisplayName("往返")
    class RoundTrip {

        @Test
        @DisplayName("toMap 的输出能再被解析回来，且语义不变")
        void roundTrip() {
            var original = policy("""
                    default: deny
                    rules:
                      - name: 只看本区域
                        roles: [sales]
                        dataset: orders
                        effect: allow
                        rows:
                          - field: orders.region
                            operator: EQ
                            value: $attr.region
                        mask: [orders.cost]
                    """);

            Map<String, Object> map = original.toMap();
            // 用 JSON 再解析一次，模拟「存库 → 读回」
            String json;
            try {
                json = new tools.jackson.databind.ObjectMapper()
                        .writeValueAsString(map);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            var back = PolicyLoader.load(json, "<roundtrip>");

            assertThat(back.fallback()).isEqualTo(RuleBasedPolicy.Default.DENY);
            assertThat(back.rules()).hasSize(1);
            var r = back.rules().get(0);
            assertThat(r.name()).isEqualTo("只看本区域");
            assertThat(r.roles()).containsExactly("sales");
            assertThat(r.rows()).hasSize(1);
            assertThat(r.rows().get(0).isAttrRef()).isTrue();
            assertThat(r.mask()).containsExactly("orders.cost");

            // 语义等价
            assertThat(back.rowScope(sales("华南"), model, ds("orders")))
                    .isInstanceOf(RowScope.Restricted.class);
        }
    }

    @Nested
    @DisplayName("被挡住的规则：写了但永远不会生效")
    class Shadowed {

        @Test
        @DisplayName("同一角色同一表，后一条永远轮不到 —— 它的 mask 根本没生效")
        void laterRuleShadowed() {
            var p = policy("""
                    rules:
                      - name: 销售能看 orders
                        roles: [sales]
                        dataset: orders
                        effect: allow
                      - name: 销售看不到金额
                        roles: [sales]
                        dataset: orders
                        effect: allow
                        mask: [amount]
                    """);

            assertThat(p.shadowedRules()).containsExactly("销售看不到金额");
        }

        @Test
        @DisplayName("角色不同不算挡住 —— 后一条对别的角色仍然生效")
        void differentRolesNotShadowed() {
            var p = policy("""
                    rules:
                      - name: 销售能看
                        roles: [sales]
                        dataset: orders
                        effect: allow
                      - name: 财务能看
                        roles: [finance]
                        dataset: orders
                        effect: allow
                    """);

            assertThat(p.shadowedRules()).isEmpty();
        }

        @Test
        @DisplayName("表不同不算挡住")
        void differentDatasetNotShadowed() {
            var p = policy("""
                    rules:
                      - name: 看 orders
                        roles: [sales]
                        dataset: orders
                        effect: allow
                      - name: 看 customers
                        roles: [sales]
                        dataset: customers
                        effect: allow
                    """);

            assertThat(p.shadowedRules()).isEmpty();
        }

        @Test
        @DisplayName("指标规则与表规则是两条通道，互不遮挡")
        void metricAndDatasetSeparate() {
            var p = policy("""
                    rules:
                      - name: 能看 orders 表
                        roles: [sales]
                        dataset: orders
                        effect: allow
                      - name: 能看 revenue 指标
                        roles: [sales]
                        metric: revenue
                        effect: allow
                    """);

            assertThat(p.shadowedRules()).isEmpty();
        }

        @Test
        @DisplayName("不带角色的规则挡住带角色的同资源规则")
        void allRolesShadowsSpecific() {
            var p = policy("""
                    rules:
                      - name: 所有人能看
                        dataset: orders
                        effect: allow
                      - name: 销售能看
                        roles: [sales]
                        dataset: orders
                        effect: allow
                    """);

            assertThat(p.shadowedRules()).containsExactly("销售能看");
        }
    }

    @Nested
    @DisplayName("按表放行也放行它的指标")
    class MetricViaDataset {

        @Test
        @DisplayName("规则只写了表 → 表上的指标可用（否则「表能查、指标不能查」没法解释）")
        void datasetRuleGrantsMetric() {
            var p = policy("""
                    rules:
                      - name: 销售能看 orders
                        roles: [sales]
                        dataset: orders
                        effect: allow
                    """);

            var revenue = model.metric("revenue").orElseThrow();
            assertThat(p.canUseMetric(sales("华东"), model, revenue))
                    .isEqualTo(AccessPolicy.Verdict.ALLOW);
        }

        @Test
        @DisplayName("按指标的规则比按表的更具体，优先")
        void metricRuleWinsOverDataset() {
            var p = policy("""
                    rules:
                      - name: 销售不能用 revenue
                        roles: [sales]
                        metric: revenue
                        effect: deny
                      - name: 销售能看 orders
                        roles: [sales]
                        dataset: orders
                        effect: allow
                    """);

            var revenue = model.metric("revenue").orElseThrow();
            assertThat(p.canUseMetric(sales("华东"), model, revenue))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
        }

        @Test
        @DisplayName("表被拒 → 表上的指标也不可用")
        void deniedDatasetDeniesMetric() {
            var p = policy("""
                    rules:
                      - name: 销售不能看 orders
                        roles: [sales]
                        dataset: orders
                        effect: deny
                    """);

            var revenue = model.metric("revenue").orElseThrow();
            assertThat(p.canUseMetric(sales("华东"), model, revenue))
                    .isEqualTo(AccessPolicy.Verdict.DENY);
        }
    }

}
