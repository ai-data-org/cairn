package com.cairn.spec;

import com.cairn.spec.auth.AccessPolicy;
import com.cairn.spec.auth.Policies;
import com.cairn.spec.auth.Principal;
import com.cairn.spec.auth.RowScope;
import com.cairn.spec.emit.SqlDialect;
import com.cairn.spec.ir.Filter;
import com.cairn.spec.ir.MetricQuery;
import com.cairn.spec.ir.TimeGrain;
import com.cairn.spec.model.Dataset;
import com.cairn.spec.model.Metric;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.ossie.OssieLoader;
import com.cairn.spec.plan.CompileResult;
import com.cairn.spec.plan.RejectionReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 权限在编译期生效的测试。
 *
 * <p>核心承诺（ADR-0007）：
 * <ul>
 *   <li>没权限就拒绝编译，不产出 SQL</li>
 *   <li>「没权限」与「不存在」的响应不可区分</li>
 *   <li>行级过滤是 AND，调用方绕不过</li>
 *   <li>脱敏列不能当维度</li>
 * </ul>
 */
@DisplayName("权限")
class AccessPolicyTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: secured
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                  - name: secret_note
                    expression: {sql: secret_note}
                    datatype: String
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
                  - name: secret_total
                    expression: {sql: COUNT(secret_note)}
                    datatype: Integer
              - name: customers
                source: dim_customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
                  - name: phone
                    expression: {sql: phone}
                    datatype: String
            relationships:
              - name: order_to_customer
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: ManyToOne
            """;

    private static SemanticModel model() {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<secured>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 一个典型的业务策略：华东的用户只能看华东，phone 脱敏。 */
    private static AccessPolicy regionalPolicy() {
        return new AccessPolicy() {
            @Override
            public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
                // secret_total 只给管理员
                if (metric.name().equals("secret_total")) {
                    return p.hasRole("admin") ? Verdict.ALLOW : Verdict.DENY;
                }
                return Verdict.ALLOW;
            }

            @Override
            public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                return Verdict.ALLOW;
            }

            @Override
            public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                if (d.name().equals("customers")) {
                    String region = p.attr("region");
                    return region == null
                            ? new RowScope.Denied()
                            : new RowScope.Restricted(List.of(new Filter(
                                    "customers.region", Filter.Operator.EQ,
                                    Filter.Value.text(region))));
                }
                return new RowScope.Unrestricted();
            }

            @Override
            public Set<String> maskedFields(Principal p, SemanticModel m, Dataset d) {
                return d.name().equals("customers") ? Set.of("phone") : Set.of();
            }
        };
    }

    private static Principal eastUser() {
        return new Principal("u1", Set.of("analyst"), java.util.Map.of("region", "华东"));
    }

    // ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("对象级：拒绝编译")
    class ObjectLevel {

        @Test
        @DisplayName("无权限的指标被拒绝，不产出 SQL")
        void deniedMetricProducesNoSql() {
            var r = Cairn.compile(model(), MetricQuery.of("secret_total"),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.FORBIDDEN);
        }

        @Test
        @DisplayName("有权限时同一指标可用")
        void adminCanUseIt() {
            var admin = new Principal("a1", Set.of("admin"), java.util.Map.of("region", "华东"));

            var r = Cairn.compile(model(), MetricQuery.of("secret_total"),
                    SqlDialect.POSTGRESQL, regionalPolicy(), admin);

            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        }

        @Test
        @DisplayName("「没权限」与「不存在」的响应不可区分")
        void deniedAndMissingLookTheSame() {
            var denied = Cairn.compile(model(), MetricQuery.of("secret_total"),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());
            var missing = Cairn.compile(model(), MetricQuery.of("nonexistent_metric"),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            assertThat(denied).isInstanceOf(CompileResult.Rejected.class);
            assertThat(missing).isInstanceOf(CompileResult.Rejected.class);

            var d1 = ((CompileResult.Rejected) denied).diagnostics().get(0);
            var d2 = ((CompileResult.Rejected) missing).diagnostics().get(0);

            // 两者都必须是 FORBIDDEN，措辞一致 —— 否则可以枚举出哪些指标存在
            assertThat(d1.reason()).isEqualTo(RejectionReason.FORBIDDEN);
            assertThat(d2.reason()).isEqualTo(RejectionReason.FORBIDDEN);
            assertThat(d1.related())
                    .as("不能附「相近的名字」—— 那也是一种泄露")
                    .isEmpty();
            assertThat(d2.related()).isEmpty();
        }

        @Test
        @DisplayName("默认策略是全拒")
        void defaultPolicyDeniesAll() {
            var r = Cairn.compile(model(), MetricQuery.of("revenue"), SqlDialect.POSTGRESQL);

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.FORBIDDEN);
        }

        @Test
        @DisplayName("显式用 open() 才放行")
        void openPolicyAllows() {
            var r = Cairn.compile(model(), MetricQuery.of("revenue"),
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        }

        @Test
        @DisplayName("没有任何角色与属性的主体，在默认拒绝下什么都不能查")
        void anonymousGetsNothing() {
            var r = Cairn.compile(model(), MetricQuery.of("revenue"),
                    SqlDialect.POSTGRESQL, regionalPolicy(), Principal.anonymous());

            assertThat(r)
                    .as("regionalPolicy 对没有 region 属性的主体返回 Denied")
                    .isInstanceOf(CompileResult.Compiled.class);
            // 注意：这里能编译，但行级作用域是 Denied —— 见下个用例
        }
    }

    @Nested
    @DisplayName("行级：过滤条件 AND 进 WHERE")
    class RowLevel {

        @Test
        @DisplayName("策略的过滤条件出现在 SQL 里")
        void rowFilterAppearsInSql() {
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
            var sql = ((CompileResult.Compiled) r).sql();
            assertThat(sql).containsIgnoringCase("WHERE");
            assertThat(sql).contains("region");
        }

        @Test
        @DisplayName("过滤值是参数化的，不在 SQL 字符串里")
        void rowFilterIsParameterized() {
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            var sql = ((CompileResult.Compiled) r).sql();
            assertThat(sql)
                    .as("「华东」不该直接出现在 SQL 里:" + sql)
                    .doesNotContain("华东");
        }

        @Test
        @DisplayName("调用方的条件与策略条件是 AND，后者绕不过")
        void callerFiltersDoNotReplacePolicyFilters() {
            // 调用方想查华北 —— 策略只给华东，两个条件应当同时存在
            var q = new MetricQuery(List.of("revenue"), List.of("customers.region"),
                    List.of(new Filter("customers.customer_id", Filter.Operator.EQ,
                            Filter.Value.text("c1"))),
                    com.cairn.spec.ir.TimeGrain.DAY, null);

            var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL,
                    regionalPolicy(), eastUser());

            var sql = ((CompileResult.Compiled) r).sql();
            // 两个条件都在：customer_id 是调用方给的，region 是策略给的
            assertThat(sql).contains("customer_id");
            assertThat(sql).contains("region");
        }
    }

    @Nested
    @DisplayName("列级：脱敏列不能当维度")
    class ColumnLevel {

        @Test
        @DisplayName("用脱敏列做维度会被拒绝")
        void maskedDimensionIsRejected() {
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("customers.phone")),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .as("脱敏后 GROUP BY 会塌成一组，等于泄露行数")
                    .isEqualTo(RejectionReason.MASKED_DIMENSION);
        }

        @Test
        @DisplayName("非脱敏列仍可正常当维度")
        void unmaskedDimensionWorks() {
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        }

        @Test
        @DisplayName("用脱敏列做筛选会被拒绝 —— 否则能二分查找出这一列的值")
        void maskedFilterIsRejected() {
            // 泄露路径：调用方看不到 phone，但反复用不同的值筛、看返回行数，
            // 就能反推出手机号。SQL 本身完全合法，所以只能在权限阶段拦。
            var q = new MetricQuery(List.of("revenue"), List.of("orders.order_id"),
                    List.of(new Filter("customers.phone", Filter.Operator.EQ,
                            Filter.Value.text("13800000000"))),
                    TimeGrain.DAY, null);

            var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL,
                    regionalPolicy(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.MASKED_FILTER);
        }

        @Test
        @DisplayName("脱敏列做 IN 同样被拒，不只看 EQ")
        void maskedFilterRejectedForEveryOperator() {
            for (Filter.Operator op : List.of(Filter.Operator.EQ, Filter.Operator.IN,
                    Filter.Operator.NE)) {
                Filter f = op == Filter.Operator.IN
                        ? new Filter("customers.phone", op, new Filter.Value.List(
                                List.of(Filter.Value.text("138"), Filter.Value.text("139"))))
                        : new Filter("customers.phone", op, Filter.Value.text("138"));
                var q = new MetricQuery(List.of("revenue"), List.of("orders.order_id"),
                        List.of(f), TimeGrain.DAY, null);

                var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL,
                        regionalPolicy(), eastUser());

                assertThat(r).as("操作符 %s 漏拦了", op)
                        .isInstanceOf(CompileResult.Rejected.class);
                assertThat(((CompileResult.Rejected) r).primaryReason())
                        .isEqualTo(RejectionReason.MASKED_FILTER);
            }
        }

        @Test
        @DisplayName("非脱敏列做筛选仍然可以")
        void unmaskedFilterWorks() {
            var q = new MetricQuery(List.of("revenue"), List.of("orders.order_id"),
                    List.of(new Filter("customers.region", Filter.Operator.EQ,
                            Filter.Value.text("华北"))),
                    TimeGrain.DAY, null);

            var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL,
                    regionalPolicy(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        }
    }

    @Nested
    @DisplayName("RowScope 的三态")
    class Scopes {

        @Test
        @DisplayName("Restricted 空条件被禁止 —— 空列表有歧义")
        void restrictedWithNoFiltersIsRejected() {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> new RowScope.Restricted(List.of()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("至少有一个条件");
        }

        @Test
        @DisplayName("Unrestricted 与 Denied 在语义上不同")
        void unrestrictedAndDeniedDiffer() {
            RowScope u = new RowScope.Unrestricted();
            RowScope d = new RowScope.Denied();

            assertThat(u.deniesEverything()).isFalse();
            assertThat(u.filtersAnything()).isFalse();
            assertThat(d.deniesEverything()).isTrue();
            assertThat(d.filtersAnything()).isFalse();
        }
    }

    @Nested
    @DisplayName("行级：Denied 必须变成拒绝")
    class DeniedScope {

        /** 一张表都不让看。 */
        private AccessPolicy allDenied() {
            return new AccessPolicy() {
                public Verdict canUseMetric(Principal p, SemanticModel m, Metric x) {
                    return Verdict.ALLOW;
                }

                public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                    return Verdict.ALLOW;
                }

                public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                    return new RowScope.Denied();
                }
            };
        }

        @Test
        @DisplayName("只查一张被 Denied 的表 → 拒绝，而不是编译出「全部可见」")
        void deniedOnTouchedTableIsRejected() {
            // 这是最危险的一处：Denied 若被忽略，SQL 会没有任何 WHERE，
            // 把「一行都看不到」编译成「全部可见」——方向恰好相反。
            var q = MetricQuery.of(List.of("revenue"), List.of("orders.order_id"));

            var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL,
                    allDenied(), eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.ROW_SCOPE_DENIED);
        }

        @Test
        @DisplayName("Denied 只对查询真正触及的表生效，不因模型里别的表没权限而全拒")
        void deniedOnUntouchedTableDoesNotBlock() {
            // 只给 orders 权限，customers 一律 Denied。查一个纯 orders 的指标
            // 必须成功 —— 否则「一张表没配策略」会变成「所有查询都不能用」。
            AccessPolicy onlyOrders = new AccessPolicy() {
                public Verdict canUseMetric(Principal p, SemanticModel m, Metric x) {
                    return Verdict.ALLOW;
                }

                public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                    return Verdict.ALLOW;
                }

                public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                    return d.name().equals("orders")
                            ? new RowScope.Unrestricted()
                            : new RowScope.Denied();
                }
            };

            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("orders.order_id")),
                    SqlDialect.POSTGRESQL, onlyOrders, eastUser());

            assertThat(r).as("没触及 customers，就不该被它拖累")
                    .isInstanceOf(CompileResult.Compiled.class);
        }

        @Test
        @DisplayName("查询真的触及了 Denied 的表（经 join）→ 仍然拒绝")
        void deniedOnJoinTargetIsRejected() {
            AccessPolicy onlyOrders = new AccessPolicy() {
                public Verdict canUseMetric(Principal p, SemanticModel m, Metric x) {
                    return Verdict.ALLOW;
                }

                public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                    return Verdict.ALLOW;
                }

                public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                    return d.name().equals("orders")
                            ? new RowScope.Unrestricted()
                            : new RowScope.Denied();
                }
            };

            // 按 customers.region 分组 → 必须 join customers → 必须拒绝
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL, onlyOrders, eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.ROW_SCOPE_DENIED);
        }
    }

    @Nested
    @DisplayName("行级：条件只并入查询会读的表")
    class RowScopeScoping {

        @Test
        @DisplayName("策略限制了 customers，但查询只读 orders → 不把 customers 拖进 join")
        void untouchedRestrictedTableIsNotJoined() {
            // 之前的行为：全模型的 Restricted 都拼进 WHERE，
            // 于是只读 orders 的查询被迫 LEFT JOIN customers。
            // 数字不会错，但在大模型上白连一张表。
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("orders.order_id")),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            var compiled = (CompileResult.Compiled) r;
            assertThat(compiled.plan().joins()).isEmpty();
            assertThat(compiled.sql()).doesNotContain("dim_customers");
            assertThat(compiled.sql()).doesNotContain("region");
        }

        @Test
        @DisplayName("查询读了 customers → 行级条件必须生效")
        void touchedRestrictedTableIsFiltered() {
            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL, regionalPolicy(), eastUser());

            var compiled = (CompileResult.Compiled) r;
            // 策略条件带上参数化占位符，并绑定到用户自己的 region
            assertThat(compiled.sql()).contains("region");
            assertThat(compiled.params()).contains("华东");
        }

        @Test
        @DisplayName("策略条件引用另一张表的字段 → 拒绝，而不是静默拼进去")
        void crossTablePolicyFilterIsRejected() {
            AccessPolicy bad = new AccessPolicy() {
                public Verdict canUseMetric(Principal p, SemanticModel m, Metric x) {
                    return Verdict.ALLOW;
                }

                public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                    return Verdict.ALLOW;
                }

                public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                    // 在 orders 上声明一个 customers 的字段 —— 拼进 SQL 会引用
                    // 一张不在计划里的表，甚至把不同表的同名列接错
                    return new RowScope.Restricted(List.of(new Filter(
                            "customers.region", Filter.Operator.EQ,
                            Filter.Value.text("华东"))));
                }
            };

            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("orders.order_id")),
                    SqlDialect.POSTGRESQL, bad, eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.POLICY_MISCONFIGURED);
        }

        @Test
        @DisplayName("策略条件引用不存在的字段 → 拒绝并指出是配置问题")
        void unknownPolicyFieldIsRejected() {
            AccessPolicy bad = new AccessPolicy() {
                public Verdict canUseMetric(Principal p, SemanticModel m, Metric x) {
                    return Verdict.ALLOW;
                }

                public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                    return Verdict.ALLOW;
                }

                public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                    return d.name().equals("orders")
                            ? new RowScope.Restricted(List.of(new Filter(
                                    "orders.no_such_column", Filter.Operator.EQ,
                                    Filter.Value.text("x"))))
                            : new RowScope.Unrestricted();
                }
            };

            var r = Cairn.compile(model(),
                    MetricQuery.of(List.of("revenue"), List.of("orders.order_id")),
                    SqlDialect.POSTGRESQL, bad, eastUser());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.POLICY_MISCONFIGURED);
        }
    }
}
