package com.liusongbo.cairn.spec.ossie;

import com.liusongbo.cairn.spec.ossie.ModelDocumentTree.DatasetView;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree.FieldView;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree.MetricView;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree.ModelView;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree.RelationshipView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型文档的保真读写（ADR-0021）。
 *
 * <h2>这里守的比本体那边更重要</h2>
 *
 * <p>模型文档里有 {@code nonportable_extensions} —— **概念归属就存在那里**。
 * 序列化时丢了它，按父概念筛选会静默不展开，而那正是这个项目一直在防的
 * 失败模式（见 ADR-0018 与悬空引用的几轮修复）。
 *
 * <p>另外 {@code ai_context}、{@code unique_keys}、{@code dialects}
 * 这些 Cairn 编译不用的字段，是别的工具与人的输入，也不能丢。
 */
@DisplayName("模型文档保真读写")
class ModelDocumentTreeTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: sales
            description: 销售模型
            ai_context:
              instructions: 用于零售分析
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [order_id]
                unique_keys:
                  - [order_id, region]
                description: 订单
                ai_context:
                  synonyms: [order, purchase]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                    datatype: Integer
                    description: 订单号
                  - name: amount
                    expression:
                      sql: amount
                      dialects:
                        - {dialect: doris, expression: amt}
                    datatype: Decimal
                    dimension: {is_time: false}
                  - name: dept
                    expression: {sql: dept}
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: Dept}
                metrics:
                  - name: order_count
                    expression: {sql: COUNT(order_id)}
                    datatype: Integer
            metrics:
              - name: revenue
                expression: {sql: SUM(orders.amount)}
                datatype: Decimal
                description: 营收
                ai_context:
                  synonyms: [sales, turnover]
            relationships:
              - name: item_to_order
                from: orders
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: MANY_TO_ONE
                ai_context:
                  synonyms: [belongs to order]
            """;

    @Nested
    @DisplayName("读")
    class Read {

        @Test
        @DisplayName("数据集 / 字段 / 指标 / 关系都能读出来")
        void readsAll() {
            var view = ModelDocumentTree.view(ModelDocumentTree.parse(MODEL));

            assertThat(view.name()).isEqualTo("sales");
            assertThat(view.datasets()).hasSize(1);
            var ds = view.datasets().get(0);
            assertThat(ds.name()).isEqualTo("orders");
            assertThat(ds.primaryKey()).containsExactly("order_id");
            assertThat(ds.fields()).hasSize(3);
            assertThat(ds.metrics()).hasSize(1);
            assertThat(view.metrics()).hasSize(1);
            assertThat(view.relationships()).hasSize(1);
        }

        @Test
        @DisplayName("字段的 expression.sql / dimension.is_time 正确读出")
        void readsFieldDetail() {
            var view = ModelDocumentTree.view(ModelDocumentTree.parse(MODEL));
            var fields = view.datasets().get(0).fields();

            assertThat(fields.get(0).sql()).isEqualTo("order_id");
            assertThat(fields.get(0).datatype()).isEqualTo("Integer");
            assertThat(fields.get(1).isTime()).isFalse();
            assertThat(fields.get(2).datatype()).isNull();
        }

        @Test
        @DisplayName("概念归属从 nonportable_extensions 里读出来 —— 表单要显示它")
        void readsConcept() {
            var view = ModelDocumentTree.view(ModelDocumentTree.parse(MODEL));

            assertThat(view.datasets().get(0).fields().get(2).concept()).isEqualTo("Dept");
        }

        @Test
        @DisplayName("关系没有 cardinality 时读成 null，不是空字符串")
        void readsMissingCardinality() {
            var doc = """
                    name: m
                    datasets:
                      - {name: a, source: t.a}
                    relationships:
                      - {name: r, from: a, to: b, from_columns: [x], to_columns: [y]}
                    """;
            var view = ModelDocumentTree.view(ModelDocumentTree.parse(doc));

            assertThat(view.relationships().get(0).cardinality()).isNull();
        }

        @Test
        @DisplayName("空文档是合法起点")
        void emptyDoc() {
            var view = ModelDocumentTree.view(ModelDocumentTree.parse(""));

            assertThat(view.datasets()).isEmpty();
            assertThat(view.metrics()).isEmpty();
        }
    }

    @Nested
    @DisplayName("写 —— 未知字段必须原样保留")
    class Fidelity {

        private String roundTrip(String doc) {
            var tree = ModelDocumentTree.parse(doc);
            return ModelDocumentTree.write(
                    ModelDocumentTree.replace(tree, ModelDocumentTree.view(tree)));
        }

        @Test
        @DisplayName("ai_context 在三个层级都保留（文档 / 数据集 / 字段 / 指标 / 关系）")
        void keepsAiContext() {
            String out = roundTrip(MODEL);

            assertThat(out).contains("instructions").contains("零售分析");
            assertThat(out).contains("synonyms");
            assertThat(out).contains("turnover");
            assertThat(out).contains("belongs to order");
        }

        @Test
        @DisplayName("unique_keys 保留 —— 编译不用，但那是模型作者写的")
        void keepsUniqueKeys() {
            String out = roundTrip(MODEL);

            assertThat(out).contains("unique_keys");
        }

        @Test
        @DisplayName("expression.dialects 保留 —— 表单只编辑 sql，方言变体是别的工具的")
        void keepsDialects() {
            String out = roundTrip(MODEL);

            assertThat(out).contains("dialects").contains("doris").contains("amt");
        }

        @Test
        @DisplayName("**概念归属保留** —— 丢了它按父概念筛选就静默失效")
        void keepsConceptOwnership() throws Exception {
            String out = roundTrip(MODEL);

            assertThat(out).contains("nonportable_extensions");
            // 不依赖引号形式（"Dept" 与 Dept 都是合法 YAML）—— 用语义验证
            assertThat(out).contains("vendor_name").contains("cairn");
            assertThat(out).containsPattern("concept:\\s*\"?Dept\"?");

            // 更有说服力的：往返后仍能被 Cairn 读成「这个字段属于 Dept」
            var model = OssieLoader.load(
                    new java.io.ByteArrayInputStream(out.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<roundtrip>");
            var dept = model.dataset("orders").orElseThrow().field("dept");
            assertThat(dept.concept()).isEqualTo("Dept");
        }

        @Test
        @DisplayName("往返后 Cairn 仍能加载，且结构不变")
        void stillLoads() throws Exception {
            String out = roundTrip(MODEL);

            var original = OssieLoader.load(
                    new java.io.ByteArrayInputStream(MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<orig>");
            var back = OssieLoader.load(
                    new java.io.ByteArrayInputStream(out.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<back>");

            assertThat(back.name()).isEqualTo(original.name());
            assertThat(back.datasets().keySet()).isEqualTo(original.datasets().keySet());
            assertThat(back.metrics().keySet()).isEqualTo(original.metrics().keySet());
        }

        @Test
        @DisplayName("幂等：往返两次的结果相同")
        void idempotent() {
            String once = roundTrip(MODEL);
            String twice = roundTrip(once);

            assertThat(twice).isEqualTo(once);
        }
    }

    @Nested
    @DisplayName("增删改")
    class Mutation {

        private ModelView withFirstField(ModelView v, FieldView f) {
            var ds = v.datasets().get(0);
            var fields = new ArrayList<>(ds.fields());
            fields.set(0, f);
            var newDs = new DatasetView(ds.name(), ds.source(), ds.primaryKey(),
                    ds.description(), fields, ds.metrics());
            return new ModelView(v.name(), v.description(), List.of(newDs),
                    v.metrics(), v.relationships());
        }

        @Test
        @DisplayName("改字段说明：只动 description，概念归属还在")
        void updatesFieldDescription() {
            var tree = ModelDocumentTree.parse(MODEL);
            var view = ModelDocumentTree.view(tree);
            var f = view.datasets().get(0).fields().get(0);

            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    withFirstField(view, new FieldView(f.name(), f.sql(), f.datatype(),
                            f.isTime(), "订单号（改）", f.concept()))));

            assertThat(out).contains("订单号（改）");
            // 概念归属仍在（用语义断言，不绑定引号）
            assertThat(out).contains("nonportable_extensions");
            assertThat(out).containsPattern("concept:\\s*\"?Dept\"?");
        }

        @Test
        @DisplayName("把字段标成时间：写 dimension.is_time")
        void marksTimeField() {
            var tree = ModelDocumentTree.parse(MODEL);
            var view = ModelDocumentTree.view(tree);
            var f = view.datasets().get(0).fields().get(0);

            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    withFirstField(view, new FieldView(f.name(), f.sql(), f.datatype(),
                            true, f.description(), f.concept()))));

            assertThat(out).contains("is_time: true");
        }

        @Test
        @DisplayName("取消时间标记：移除 is_time，空 dimension 整个删掉")
        void unmarksTimeField() {
            var doc = """
                    name: m
                    datasets:
                      - name: a
                        source: t.a
                        fields:
                          - name: x
                            expression: {sql: x}
                            dimension: {is_time: true}
                    """;
            var tree = ModelDocumentTree.parse(doc);
            var ds = ModelDocumentTree.view(tree).datasets().get(0);
            var f = ds.fields().get(0);
            var newDs = new DatasetView(ds.name(), ds.source(), ds.primaryKey(), ds.description(),
                    List.of(new FieldView(f.name(), f.sql(), f.datatype(), false,
                            f.description(), f.concept())), ds.metrics());
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView("m", null, List.of(newDs), List.of(), List.of())));

            assertThat(out).doesNotContain("is_time");
            assertThat(out).doesNotContain("dimension");
        }

        @Test
        @DisplayName("给关系补 cardinality")
        void addsCardinality() {
            var doc = """
                    name: m
                    datasets:
                      - {name: a, source: t.a}
                      - {name: b, source: t.b}
                    relationships:
                      - {name: r, from: a, to: b, from_columns: [x], to_columns: [id]}
                    """;
            var tree = ModelDocumentTree.parse(doc);
            var rel = new RelationshipView("r", "a", "b", List.of("x"), List.of("id"), "MANY_TO_ONE");
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView("m", null,
                            List.of(new DatasetView("a", "t.a", List.of(), null, List.of(), List.of()),
                                    new DatasetView("b", "t.b", List.of(), null, List.of(), List.of())),
                            List.of(), List.of(rel))));

            assertThat(out).containsPattern("cardinality:\\s*\"?MANY_TO_ONE\"?");
        }

        @Test
        @DisplayName("**类型保真**：数字样的字符串不能变成数字")
        void keepsStringTypes() {
            // 实测过：开了 YAMLGenerator.Feature.MINIMIZE_QUOTES 之后
            // "123" 被写成 123 —— 字符串变成数字，往返就改了语义。
            // 而且 version: "0.3.0.dev0" 也会丢掉引号。
            String doc = """
                    version: "0.3.0.dev0"
                    name: m
                    datasets:
                      - name: a
                        source: t.a
                        fields:
                          - name: x
                            expression: {sql: "123"}
                    """;
            var tree = ModelDocumentTree.parse(doc);
            String out = ModelDocumentTree.write(
                    ModelDocumentTree.replace(tree, ModelDocumentTree.view(tree)));

            assertThat(out).contains("\"0.3.0.dev0\"");
            assertThat(out).contains("\"123\"");

            // 更硬的证据：重新解析后表达式的值仍等于原值
            var back = ModelDocumentTree.view(ModelDocumentTree.parse(out));
            assertThat(back.datasets().get(0).fields().get(0).sql()).isEqualTo("123");
        }

        @Test
        @DisplayName("**表单不提交指标时，顶层指标必须保留** —— 否则保存一次模型指标全没了")
        void keepsTopLevelMetricsWhenNotSubmitted() {
            var tree = ModelDocumentTree.parse(MODEL);
            var view = ModelDocumentTree.view(tree);

            // 模拟表单：只提交数据集，不提交顶层指标（这一版表单不编辑它们）
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(view.name(), view.description(), view.datasets(),
                            List.of(), view.relationships())));

            assertThat(out).contains("revenue");
            assertThat(out).contains("turnover");
            // 也不能写成空数组 —— 那在 YAML 里是「指标被删光了」
            assertThat(out).doesNotContain("metrics: []");
        }

        @Test
        @DisplayName("**表单不提交 dataset 指标时，也要保留**")
        void keepsDatasetMetricsWhenNotSubmitted() {
            var tree = ModelDocumentTree.parse(MODEL);
            var view = ModelDocumentTree.view(tree);
            var ds = view.datasets().get(0);

            // 模拟表单：dataset 的 metrics 传空
            var emptyDs = new DatasetView(ds.name(), ds.source(), ds.primaryKey(),
                    ds.description(), ds.fields(), List.of());
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(view.name(), view.description(), List.of(emptyDs),
                            view.metrics(), view.relationships())));

            assertThat(out).contains("order_count");
        }

        @Test
        @DisplayName("删字段：字段没了，但指标表达式里的引用原样保留")
        void removesField() {
            var tree = ModelDocumentTree.parse(MODEL);
            var view = ModelDocumentTree.view(tree);
            // 只保留 order_id 一个字段 —— 删掉 amount / dept
            var newDs = new DatasetView("orders", "dw.orders", List.of("order_id"),
                    "订单", List.of(new FieldView("order_id", "order_id", "Integer",
                    false, null, null)), List.of());
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView("sales", "销售模型", List.of(newDs), view.metrics(), List.of())));

            // 字段列表里只剩一个
            var back = ModelDocumentTree.view(ModelDocumentTree.parse(out));
            assertThat(back.datasets().get(0).fields()).extracting(FieldView::name)
                    .containsExactly("order_id");
            // 但顶层指标原样保留（表单没提交它们，就不该删）
            assertThat(back.metrics()).extracting(MetricView::name)
                    .containsExactly("revenue");
            // 未知字段仍在：数据集的 ai_context 没丢
            assertThat(out).contains("purchase");
        }
    }

    @Nested
    @DisplayName("校验")
    class Validation {

        @Test
        @DisplayName("数据集重名被拒绝")
        void rejectsDuplicateDatasets() {
            var tree = ModelDocumentTree.parse("name: m\ndatasets: []\n");
            var ds = new DatasetView("a", "t.a", List.of(), null, List.of(), List.of());

            assertThatThrownBy(() -> ModelDocumentTree.replace(tree,
                    new ModelView("m", null, List.of(ds, ds), List.of(), List.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重名");
        }

        @Test
        @DisplayName("字段重名被拒绝")
        void rejectsDuplicateFields() {
            var tree = ModelDocumentTree.parse("name: m\ndatasets: []\n");
            var f = new FieldView("x", "x", null, false, null, null);
            var ds = new DatasetView("a", "t.a", List.of(), null, List.of(f, f), List.of());

            assertThatThrownBy(() -> ModelDocumentTree.replace(tree,
                    new ModelView("m", null, List.of(ds), List.of(), List.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重名");
        }

        @Test
        @DisplayName("字段缺表达式被拒绝 —— 那会渲染出空 SELECT")
        void rejectsEmptyExpression() {
            var tree = ModelDocumentTree.parse("name: m\ndatasets: []\n");
            var ds = new DatasetView("a", "t.a", List.of(), null,
                    List.of(new FieldView("x", "  ", null, false, null, null)), List.of());

            assertThatThrownBy(() -> ModelDocumentTree.replace(tree,
                    new ModelView("m", null, List.of(ds), List.of(), List.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("表达式");
        }

        @Test
        @DisplayName("模型名为空被拒绝")
        void rejectsEmptyName() {
            var tree = ModelDocumentTree.parse("name: m\ndatasets: []\n");

            assertThatThrownBy(() -> ModelDocumentTree.replace(tree,
                    new ModelView("  ", null, List.of(), List.of(), List.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型名");
        }
    }

    @Nested
    @DisplayName("关系的层级声明（ADR-0029）")
    class Hierarchy {

        private static final String DOC = """
                version: "0.3.0.dev0"
                name: tree
                datasets:
                  - name: depts
                    source: dw.depts
                    primary_key: [dept_id]
                    fields:
                      - name: dept_id
                        expression: {sql: dept_id}
                      - name: parent_id
                        expression: {sql: parent_id}
                relationships:
                  - name: dept_parent
                    from: depts
                    to: depts
                    from_columns: [parent_id]
                    to_columns: [dept_id]
                    cardinality: MANY_TO_ONE
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {hierarchy: Dept}
                  - name: plain
                    from: depts
                    to: depts
                    from_columns: [parent_id]
                    to_columns: [dept_id]
                    cardinality: MANY_TO_ONE
                """;

        @Test
        @DisplayName("读出层级名；普通关系读成空")
        void readsHierarchy() {
            var v = ModelDocumentTree.view(ModelDocumentTree.parse(DOC));
            assertThat(v.relationships().get(0).hierarchy()).isEqualTo("Dept");
            assertThat(v.relationships().get(1).hierarchy()).isNull();
        }

        @Test
        @DisplayName("写回时层级保留，ai_context 等未知字段不丢")
        void writeKeepsHierarchy() {
            var tree = ModelDocumentTree.parse(DOC);
            var v = ModelDocumentTree.view(tree);
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree, v));
            assertThat(out).contains("hierarchy");
            assertThat(out).contains("Dept");
            assertThat(ModelDocumentTree.view(ModelDocumentTree.parse(out))
                    .relationships().get(0).hierarchy()).isEqualTo("Dept");
        }

        @Test
        @DisplayName("清空层级：扩展块整个去掉，不留空 data")
        void clearingRemovesBlock() {
            var tree = ModelDocumentTree.parse(DOC);
            var v = ModelDocumentTree.view(tree);
            var rels = List.of(
                    new RelationshipView("dept_parent", "depts", "depts",
                            List.of("parent_id"), List.of("dept_id"), "MANY_TO_ONE", null),
                    v.relationships().get(1));
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(v.name(), v.description(), v.datasets(), v.metrics(), rels)));

            assertThat(out).doesNotContain("nonportable_extensions");
            assertThat(out).doesNotContain("hierarchy");
        }

        @Test
        @DisplayName("同一扩展块里别的 cairn 键不能因为清层级被删掉")
        void clearingKeepsOtherCairnKeys() {
            String doc = DOC.replace("data: {hierarchy: Dept}",
                    "data: {hierarchy: Dept, something_else: keep}");
            var tree = ModelDocumentTree.parse(doc);
            var v = ModelDocumentTree.view(tree);
            var rels = List.of(
                    new RelationshipView("dept_parent", "depts", "depts",
                            List.of("parent_id"), List.of("dept_id"), "MANY_TO_ONE", null),
                    v.relationships().get(1));
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(v.name(), v.description(), v.datasets(), v.metrics(), rels)));

            assertThat(out).contains("something_else");
            assertThat(out).doesNotContain("hierarchy");
        }

        @Test
        @DisplayName("闭包表既能读简写字符串，也能读 {table: ...} 映射")
        void readsClosureInBothShapes() {
            for (String shape : List.of("closure: dw.dept_closure",
                    "closure:\n                          table: dw.dept_closure")) {
                String doc = DOC.replace("data: {hierarchy: Dept}",
                        "data:\n                        hierarchy: Dept\n                        "
                                + shape);
                var v = ModelDocumentTree.view(ModelDocumentTree.parse(doc));
                assertThat(v.relationships().get(0).closureTable())
                        .as("闭包表应从 %s 读出来", shape)
                        .isEqualTo("dw.dept_closure");
            }
        }

        @Test
        @DisplayName("写回闭包表后还能重新加载 —— 表单改的东西必须是自己能读的")
        void writeClosureRoundTrips() throws Exception {
            var tree = ModelDocumentTree.parse(DOC);
            var v = ModelDocumentTree.view(tree);
            var first = v.relationships().get(0);
            var rels = List.of(
                    new RelationshipView(first.name(), first.from(), first.to(),
                            first.fromColumns(), first.toColumns(), first.cardinality(),
                            "Dept", "dw.dept_closure"),
                    v.relationships().get(1));
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(v.name(), v.description(), v.datasets(), v.metrics(), rels)));

            var reloaded = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            out.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<rt>");
            var ct = reloaded.hierarchyOf("Dept").closure();
            assertThat(ct).isNotNull();
            assertThat(ct.table()).isEqualTo("dw.dept_closure");
            assertThat(ct.ancestorColumn()).isEqualTo("ancestor");
        }

        @Test
        @DisplayName("自定义列名不是表单编辑的东西 —— 改别的字段时不能被冲掉")
        void customClosureColumnsSurviveEdits() {
            String doc = DOC.replace("data: {hierarchy: Dept}",
                    String.join("\n",
                            "data:",
                            "                        hierarchy: Dept",
                            "                        closure:",
                            "                          table: dw.dept_closure",
                            "                          ancestor: anc",
                            "                          descendant: desc_"));
            var tree = ModelDocumentTree.parse(doc);
            var v = ModelDocumentTree.view(tree);
            var first = v.relationships().get(0);
            // 表单只动描述之类不相干的字段：层级与闭包表名原样带回
            var rels = List.of(
                    new RelationshipView(first.name(), first.from(), first.to(),
                            first.fromColumns(), first.toColumns(), first.cardinality(),
                            first.hierarchy(), first.closureTable()),
                    v.relationships().get(1));
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(v.name(), v.description(), v.datasets(), v.metrics(), rels)));

            assertThat(out).contains("anc").contains("desc_");
        }

        @Test
        @DisplayName("清空层级时闭包表一起清掉 —— 留着会写出一份加载不回来的文档")
        void clearingHierarchyClearsClosure() {
            String doc = DOC.replace("data: {hierarchy: Dept}",
                    "data: {hierarchy: Dept, closure: dw.dept_closure}");
            var tree = ModelDocumentTree.parse(doc);
            var v = ModelDocumentTree.view(tree);
            var rels = List.of(
                    new RelationshipView("dept_parent", "depts", "depts",
                            List.of("parent_id"), List.of("dept_id"), "MANY_TO_ONE", null, null),
                    v.relationships().get(1));
            String out = ModelDocumentTree.write(ModelDocumentTree.replace(tree,
                    new ModelView(v.name(), v.description(), v.datasets(), v.metrics(), rels)));

            assertThat(out).doesNotContain("closure");
            assertThat(out).doesNotContain("nonportable_extensions");
        }
    }
}
