package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨模型血缘：模型之间靠什么连起来。
 *
 * <h2>这组测试守的是「不假报」</h2>
 *
 * <p>跨模型血缘最容易犯的错是**把巧合当依赖**：两个模型都有
 * {@code orders.amount} 就说是同一条血缘。那会让人去做无谓的联动回归。
 *
 * <p>所以重点测边界：同名要标成弱信号、不同表不连、只在 A 里出现的
 * 连接点不能凭空多出 B 的一侧。
 */
@DisplayName("跨模型血缘")
class CrossModelLineageTest {

    /** 销售模型：读 dw.orders，region 挂 Region 概念。 */
    private static final String SALES = """
            version: "0.3.0.dev0"
            name: sales
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                  - name: region
                    expression: {sql: region}
                    datatype: String
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: Region}
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    /** 财务模型：也读 dw.orders，也有 Region 概念，也有 orders.amount。 */
    private static final String FINANCE = """
            version: "0.3.0.dev0"
            name: finance
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                  - name: region
                    expression: {sql: region}
                    datatype: String
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: Region}
                metrics:
                  - name: booked
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    /** 人事模型：完全不相干 —— 用来验证「不假报」。 */
    private static final String HR = """
            version: "0.3.0.dev0"
            name: hr
            datasets:
              - name: employees
                source: dw.employees
                primary_key: [emp_id]
                fields:
                  - name: emp_id
                    expression: {sql: emp_id}
                  - name: name
                    expression: {sql: name}
                    datatype: String
            """;

    /** 与 sales 同名字段但不同物理表 —— 同名不该被当成强依赖。 */
    private static final String OTHER = """
            version: "0.3.0.dev0"
            name: other
            datasets:
              - name: orders
                source: dw.other_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
            """;

    private static SemanticModel load(String yaml, String tag) throws Exception {
        return OssieLoader.load(
                new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)), tag);
    }

    private static Map<String, SemanticModel> models(String... pairs) throws Exception {
        Map<String, SemanticModel> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], load(pairs[i + 1], "<" + pairs[i] + ">"));
        }
        return m;
    }

    @Nested
    @DisplayName("三条连接线")
    class Kinds {

        @Test
        @DisplayName("共享物理表 → PHYSICAL_TABLE")
        void physicalTable() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES, "finance", FINANCE));

            assertThat(r.links()).anySatisfy(l -> {
                assertThat(l.kind()).isEqualTo(CrossModelLineage.LinkKind.PHYSICAL_TABLE);
                assertThat(l.key()).isEqualTo("dw.orders");
                assertThat(l.aModel()).isEqualTo("finance");
                assertThat(l.bModel()).isEqualTo("sales");
                assertThat(l.aRefs()).containsExactly("orders");
            });
        }

        @Test
        @DisplayName("共享概念 → CONCEPT，且带上字段位置")
        void concept() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES, "finance", FINANCE));

            assertThat(r.links()).anySatisfy(l -> {
                assertThat(l.kind()).isEqualTo(CrossModelLineage.LinkKind.CONCEPT);
                assertThat(l.key()).isEqualTo("Region");
                assertThat(l.aRefs()).containsExactly("orders.region");
                assertThat(l.bRefs()).containsExactly("orders.region");
            });
        }

        @Test
        @DisplayName("同名字段 → FIELD_NAME，且标成弱信号")
        void fieldNameIsWeak() throws Exception {
            // 用两个**没有**强连接的模型：同名是唯一线索，这时该报
            var r = CrossModelLineage.analyze(models("sales", SALES, "other", OTHER));

            var sameName = r.links().stream()
                    .filter(l -> l.kind() == CrossModelLineage.LinkKind.FIELD_NAME)
                    .toList();
            assertThat(sameName).isNotEmpty();
            assertThat(sameName).allSatisfy(l -> {
                assertThat(l.weak())
                        .as("同名不代表同一列 —— 当成强依赖会误导人")
                        .isTrue();
                assertThat(r.strongLinks()).doesNotContain(l);
            });
        }

        @Test
        @DisplayName("已有强连接的模型对，不再重复报同名字段 —— 那是冗余噪音")
        void weakLinksSuppressedWhenStrongExists() throws Exception {
            // sales 与 finance 共享表、共享概念。orders.amount 的同名连接
            // 已经被「共享 dw.orders」说清楚了 —— 再列一遍会让人以为
            // 还有一条独立的依赖。
            var r = CrossModelLineage.analyze(models("sales", SALES, "finance", FINANCE));

            assertThat(r.strongLinks()).isNotEmpty();
            assertThat(r.links())
                    .as("强信号已覆盖这对模型，弱信号应当全部去掉")
                    .allSatisfy(l -> assertThat(l.weak()).isFalse());
        }
    }

    @Nested
    @DisplayName("不假报")
    class NoFalsePositives {

        @Test
        @DisplayName("完全不相干的模型之间没有连接")
        void unrelatedModels() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES, "hr", HR));

            assertThat(r.links()).isEmpty();
            assertThat(r.connects("sales", "hr")).isFalse();
        }

        @Test
        @DisplayName("同名字段但物理表不同 → 只有弱信号，没有强信号")
        void sameFieldNameDifferentTable() throws Exception {
            // other 与 sales 都有 orders.amount，但一张是 dw.orders、
            // 一张是 dw.other_orders。物理表不同 → 不能证明是同一列
            var r = CrossModelLineage.analyze(models("sales", SALES, "other", OTHER));

            assertThat(r.strongLinks())
                    .as("物理表与概念都不同，不该有强连接")
                    .isEmpty();
            assertThat(r.links())
                    .as("但同名字段仍然要报出来，只是标成弱信号")
                    .isNotEmpty()
                    .allSatisfy(l -> {
                        assertThat(l.kind()).isEqualTo(CrossModelLineage.LinkKind.FIELD_NAME);
                        assertThat(l.weak()).isTrue();
                    });
        }

        @Test
        @DisplayName("单模型 → 没有任何跨模型连接")
        void singleModel() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES));

            assertThat(r.models()).containsExactly("sales");
            assertThat(r.links()).isEmpty();
        }

        @Test
        @DisplayName("空输入 → 空报告，不抛异常")
        void empty() {
            var r = CrossModelLineage.analyze(Map.of());

            assertThat(r.models()).isEmpty();
            assertThat(r.links()).isEmpty();
            assertThat(r.connects("a", "b")).isFalse();
        }

        @Test
        @DisplayName("三个模型共享同一张表 → 三条边，不是一条")
        void threeWaySharing() throws Exception {
            var third = """
                    version: "0.3.0.dev0"
                    name: ops
                    datasets:
                      - name: o
                        source: dw.orders
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                    """;
            var r = CrossModelLineage.analyze(
                    models("sales", SALES, "finance", FINANCE, "ops", third));

            var table = r.links().stream()
                    .filter(l -> l.kind() == CrossModelLineage.LinkKind.PHYSICAL_TABLE)
                    .toList();
            assertThat(table).hasSize(3); // (f,s) (f,o) (o,s)
        }
    }

    @Nested
    @DisplayName("图")
    class Graph {

        @Test
        @DisplayName("每个模型一个节点，linkCount 是它参与的连接数")
        void nodes() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES, "finance", FINANCE));
            var g = CrossModelLineage.graph(r);

            assertThat(g.nodes()).extracting(CrossModelLineage.Node::name)
                    .containsExactlyInAnyOrder("sales", "finance");
            assertThat(g.nodes()).allSatisfy(n -> {
                assertThat(n.id()).isEqualTo("model:" + n.name());
                assertThat(n.linkCount()).isGreaterThan(0);
            });
        }

        @Test
        @DisplayName("两个模型之间多条连接合并成一条边，weight 是条数")
        void mergedEdges() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES, "finance", FINANCE));
            var g = CrossModelLineage.graph(r);

            // 一对模型之间：物理表 + 概念 + 若干同名字段 → 一条边
            assertThat(g.edges()).hasSize(1);
            var e = g.edges().get(0);
            assertThat(e.weight()).isEqualTo(r.links().size());
            assertThat(e.strong()).isTrue();
            assertThat(e.kinds()).contains(
                    CrossModelLineage.LinkKind.PHYSICAL_TABLE,
                    CrossModelLineage.LinkKind.CONCEPT);
        }

        @Test
        @DisplayName("只有弱信号的边 → strong=false（画图时画虚线）")
        void weakEdge() throws Exception {
            var r = CrossModelLineage.analyze(models("sales", SALES, "other", OTHER));
            var g = CrossModelLineage.graph(r);

            assertThat(g.edges()).hasSize(1);
            assertThat(g.edges().get(0).strong()).isFalse();
        }

        @Test
        @DisplayName("边的两端都是存在的节点 —— 不然图画不出来")
        void edgesReferenceRealNodes() throws Exception {
            var r = CrossModelLineage.analyze(
                    models("sales", SALES, "finance", FINANCE, "hr", HR));
            var g = CrossModelLineage.graph(r);

            // 比 id 而不是 name：边端点用的是节点 id，前端按 id 连线。
            // 之前这里比的是 name，所以「id 带 model: 前缀、边不带」这个
            // bug 测不出来 —— 前端会画出一条连不到任何节点的线。
            var ids = g.nodes().stream().map(CrossModelLineage.Node::id).toList();
            assertThat(g.edges()).allSatisfy(e -> {
                assertThat(ids).contains(e.from());
                assertThat(ids).contains(e.to());
            });
        }
    }
}
