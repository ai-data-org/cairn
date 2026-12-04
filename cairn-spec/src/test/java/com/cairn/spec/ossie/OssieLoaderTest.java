package com.cairn.spec.ossie;

import com.cairn.spec.model.Cardinality;
import com.cairn.spec.model.Dataset;
import com.cairn.spec.model.Field;
import com.cairn.spec.model.SemanticModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ossie 加载的测试。
 *
 * <p>夹具用的是 Ossie 官方仓库的示例(minimal / tpcds),不是自己编的。
 * 这样一条「能加载官方示例」的断言,等价于「我们的映射没有偏离规范」。
 */
@DisplayName("Ossie 加载")
class OssieLoaderTest {

    @Nested
    @DisplayName("官方示例")
    class OfficialExamples {

        @Test
        @DisplayName("minimal.yaml 能加载,且字段与指标都在")
        void loadsMinimalYaml() throws IOException {
            SemanticModel m = OssieLoader.loadResource("ossie/minimal.yaml");

            assertThat(m.name()).isEqualTo("minimal");
            assertThat(m.datasets()).containsOnlyKeys("orders");

            Dataset orders = m.dataset("orders").orElseThrow();
            assertThat(orders.source()).isEqualTo("sales.public.orders");
            assertThat(orders.primaryKey()).containsExactly("order_id");
            assertThat(orders.field("order_id")).isNotNull();
            assertThat(orders.field("order_id").datatype()).isEqualTo(Field.LogicalType.INTEGER);

            assertThat(m.metrics()).containsOnlyKeys("order_count");
        }

        @Test
        @DisplayName("minimal.json 与 minimal.yaml 得到同一个模型")
        void jsonAndYamlAgree() throws IOException {
            SemanticModel yaml = OssieLoader.loadResource("ossie/minimal.yaml");
            SemanticModel json = OssieLoader.loadResource("ossie/minimal.json");

            assertThat(json.name()).isEqualTo(yaml.name());
            assertThat(json.datasets().keySet()).isEqualTo(yaml.datasets().keySet());
            assertThat(json.metrics().keySet()).isEqualTo(yaml.metrics().keySet());
        }

        @Test
        @DisplayName("TPC-DS 完整模型能加载:多数据集、复合主键、多关系")
        void loadsTpcds() throws IOException {
            SemanticModel m = OssieLoader.loadResource("ossie/tpcds_semantic_model.yaml");

            assertThat(m.name()).isEqualTo("tpcds_retail_model");
            assertThat(m.datasets()).isNotEmpty();

            Dataset storeSales = m.dataset("store_sales").orElseThrow();
            assertThat(storeSales.primaryKey())
                    .as("复合主键要完整保留")
                    .containsExactly("ss_item_sk", "ss_ticket_number");

            assertThat(m.joinGraph().neighbors("store_sales"))
                    .as("store_sales 应该能连到维度表")
                    .isNotEmpty();
        }

        @Test
        @DisplayName("TPC-DS 的 relationship 没有写 cardinality,全部记为 UNKNOWN")
        void tpcdsRelationshipsHaveUnknownCardinality() throws IOException {
            SemanticModel m = OssieLoader.loadResource("ossie/tpcds_semantic_model.yaml");

            // 官方示例一个 cardinality 都没写。这正是 ADR-0003 要处理的情况:
            // 规范说「默认 ManyToOne」,但我们不能替他假设安全。
            var paths = m.joinGraph().simplePaths("store_sales", "customer", 50);
            assertThat(paths).isNotEmpty();
            assertThat(paths.get(0).mayExpand())
                    .as("缺基数就不能证明不放大")
                    .isTrue();
        }
    }

    @Nested
    @DisplayName("基数映射 —— ADR-0003 的执行")
    class CardinalityMapping {

        @Test
        @DisplayName("写了 ManyToOne 就是 MANY_TO_ONE")
        void explicitManyToOne() {
            assertThat(OssieLoader.toCardinality("ManyToOne", "r", "t"))
                    .isEqualTo(Cardinality.MANY_TO_ONE);
        }

        @Test
        @DisplayName("没写 census 一律 UNKNOWN,不默认成 ManyToOne")
        void absentIsUnknownNotManyToOne() {
            assertThat(OssieLoader.toCardinality(null, "r", "t"))
                    .as("规范默认 ManyToOne,但那会把「没写」当成「安全」")
                    .isEqualTo(Cardinality.UNKNOWN);
            assertThat(OssieLoader.toCardinality("  ", "r", "t"))
                    .isEqualTo(Cardinality.UNKNOWN);
        }

        @Test
        @DisplayName("不认识的取值记为 UNKNOWN,而不是让整个模型加载失败")
        void unknownValueIsUnknownNotFailure() {
            assertThat(OssieLoader.toCardinality("ManyToMany", "r", "t"))
                    .as("Ossie 明说不支持多对多;将来若加,我们要能优雅降级")
                    .isEqualTo(Cardinality.UNKNOWN);
        }

        @Test
        @DisplayName("大小写与下划线变体都能识别")
        void caseInsensitive() {
            assertThat(OssieLoader.toCardinality("onetomany", "r", "t"))
                    .isEqualTo(Cardinality.ONE_TO_MANY);
            assertThat(OssieLoader.toCardinality("OneToOne", "r", "t"))
                    .isEqualTo(Cardinality.ONE_TO_ONE);
        }
    }

    @Nested
    @DisplayName("拒绝错误文档")
    class RejectsBadDocuments {

        @Test
        @DisplayName("版本不符要拒绝,而不是尽力解释")
        void rejectsUnsupportedVersion() {
            String yaml = """
                    version: "0.9.0"
                    name: futuristic
                    datasets:
                      - name: t
                        source: s.t
                    """;
            assertThatThrownBy(() -> loadString(yaml))
                    .isInstanceOf(OssieLoader.OssieLoadException.class)
                    .hasMessageContaining("不支持的 Ossie 版本");
        }

        @Test
        @DisplayName("空的 datasets 要拒绝")
        void rejectsEmptyDatasets() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: empty
                    datasets: []
                    """;
            assertThatThrownBy(() -> loadString(yaml))
                    .isInstanceOf(OssieLoader.OssieLoadException.class)
                    .hasMessageContaining("datasets 不能为空");
        }

        @Test
        @DisplayName("字段缺 expression.sql 要拒绝,不能拿 name 兜底")
        void rejectsFieldWithoutExpression() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: broken
                    datasets:
                      - name: t
                        source: s.t
                        fields:
                          - name: col
                    """;
            assertThatThrownBy(() -> loadString(yaml))
                    .isInstanceOf(OssieLoader.OssieLoadException.class)
                    .hasMessageContaining("缺 expression.sql");
        }

        @Test
        @DisplayName("关系指向不存在的 dataset 要拒绝,并说明是哪个文件")
        void rejectsDanglingRelationship() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: dangling
                    datasets:
                      - name: t
                        source: s.t
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                    relationships:
                      - name: to_ghost
                        from: t
                        to: ghost
                        from_columns: [id]
                        to_columns: [id]
                    """;
            assertThatThrownBy(() -> loadString(yaml))
                    .isInstanceOf(OssieLoader.OssieLoadException.class)
                    .hasMessageContaining("不存在的 dataset");
        }

        @Test
        @DisplayName("未知字段要拒绝 —— 不能悄悄忽略规范外的东西")
        void rejectsUnknownFields() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: odd
                    datasets:
                      - name: t
                        source: s.t
                        made_up_field: 42
                    """;
            assertThatThrownBy(() -> loadString(yaml))
                    .isInstanceOf(OssieLoader.OssieLoadException.class);
        }
    }

    @Nested
    @DisplayName("内部推断")
    class Inference {

        @Test
        @DisplayName("有 dataset-scoped 指标的算 FACT,没有的算 DIMENSION")
        void infersDatasetKind() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: kinds
                    datasets:
                      - name: sales
                        source: s.sales
                        fields:
                          - name: amount
                            expression: {sql: amount}
                            datatype: Decimal
                        metrics:
                          - name: total
                            expression: {sql: SUM(amount)}
                      - name: dim_product
                        source: s.dim_product
                        fields:
                          - name: id
                            expression: {sql: id}
                    """;
            SemanticModel m = loadString(yaml);

            assertThat(m.dataset("sales").orElseThrow().kind()).isEqualTo(Dataset.DatasetKind.FACT);
            assertThat(m.dataset("dim_product").orElseThrow().kind())
                    .isEqualTo(Dataset.DatasetKind.DIMENSION);
        }

        @Test
        @DisplayName("dataset-scoped 指标的 owner 指向自己,model-scoped 的为空")
        void assignsMetricOwner() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: owners
                    datasets:
                      - name: sales
                        source: s.sales
                        fields:
                          - name: amount
                            expression: {sql: amount}
                            datatype: Decimal
                        metrics:
                          - name: total
                            expression: {sql: SUM(amount)}
                    metrics:
                      - name: cross_total
                        expression: {sql: SUM(sales.amount)}
                    """;
            SemanticModel m = loadString(yaml);

            assertThat(m.metric("total").orElseThrow().owner())
                    .as("dataset-scoped 指标知道自己属于哪张表")
                    .isEqualTo("sales");
            assertThat(m.metric("cross_total").orElseThrow().owner())
                    .as("model-scoped 指标跨表,没有 owner")
                    .isNull();
        }

        @Test
        @DisplayName("Ossie 的三种时间类型都归为 TIMESTAMP")
        void mapsTemporalTypes() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: times
                    datasets:
                      - name: t
                        source: s.t
                        fields:
                          - name: d
                            expression: {sql: d}
                            datatype: Date
                            dimension: {is_time: true}
                          - name: ts
                            expression: {sql: ts}
                            datatype: DateTime
                          - name: tz
                            expression: {sql: tz}
                            datatype: DateTimeTz
                    """;
            SemanticModel m = loadString(yaml);
            Dataset t = m.dataset("t").orElseThrow();

            assertThat(t.field("d").isTime()).isTrue();
            assertThat(t.field("d").datatype()).isEqualTo(Field.LogicalType.DATE);
            assertThat(t.field("ts").datatype()).isEqualTo(Field.LogicalType.TIMESTAMP);
            assertThat(t.field("tz").datatype()).isEqualTo(Field.LogicalType.TIMESTAMP);
        }
    }

    @Nested
    @DisplayName("聚合内引用检测 —— 角色推断的依据")
    class AggregateDetection {

        @Test
        @DisplayName("引用在聚合函数里才算被聚合")
        void insideAggregate() {
            assertThat(OssieLoader.appearsInsideAggregate(
                    "SUM(store_sales.amount)", "store_sales.")).isTrue();
            assertThat(OssieLoader.appearsInsideAggregate(
                    "COUNT(DISTINCT customer.id)", "customer.")).isTrue();
        }

        @Test
        @DisplayName("只是参与分组或分母的引用不算")
        void outsideAggregate() {
            assertThat(OssieLoader.appearsInsideAggregate(
                    "SUM(a.x) / COUNT(b.y)", "a.")).isTrue();
            assertThat(OssieLoader.appearsInsideAggregate(
                    "SUM(a.x) / COUNT(b.y)", "b.")).isTrue();
            // 只在窗口函数的 PARTITION BY 里出现,不是被聚合的
            assertThat(OssieLoader.appearsInsideAggregate(
                    "RANK() OVER (PARTITION BY store.id ORDER BY SUM(sales.x))", "store."))
                    .as("PARTITION BY 里的引用不是聚合来源")
                    .isFalse();
        }

        @Test
        @DisplayName("嵌套括号要正确配对,别把邻居算进来")
        void nestedParens() {
            // SUM(COALESCE(a.x, 0)) 里 a.x 在聚合内
            assertThat(OssieLoader.appearsInsideAggregate(
                    "SUM(COALESCE(a.x, 0))", "a.")).isTrue();
            // SUM(b.y) 之后的 a. 在聚合外
            assertThat(OssieLoader.appearsInsideAggregate(
                    "SUM(b.y) + a.z", "a.")).isFalse();
        }

        @Test
        @DisplayName("大小写不敏感")
        void caseInsensitive() {
            assertThat(OssieLoader.appearsInsideAggregate(
                    "sum(sales.amount)", "sales.")).isTrue();
        }
    }

    private SemanticModel loadString(String yaml) {
        try {
            return OssieLoader.load(new java.io.ByteArrayInputStream(
                    yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            // load(InputStream, String) 声明了 IOException,但字节数组流不会真的抛。
            // 包成 RuntimeException,让测试方法不必逐个声明 throws。
            throw new IllegalStateException(e);
        }
    }
}
