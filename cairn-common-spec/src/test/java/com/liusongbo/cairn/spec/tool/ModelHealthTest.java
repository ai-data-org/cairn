package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 健康度评分的测试。
 *
 * <p>重点不是「分数等于多少」，而是**分数与可用性的关系**：
 * 盖上阻断项时分数必须显著掉下来，且 {@code usable()} 必须为 false。
 * 分数一旦和「能不能用」脱钩，它就是个装饰性的数字。
 */
@DisplayName("模型健康度")
class ModelHealthTest {

    private static final String HEALTHY = """
            version: "0.3.0.dev0"
            name: healthy
            datasets:
              - name: orders
                source: s.orders
                description: 订单事实表
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: amount
                    expression: {sql: amount}
                metrics:
                  - name: revenue
                    description: 成交金额
                    expression: {sql: SUM(amount)}
              - name: customers
                source: s.customers
                description: 客户维度
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
            relationships:
              - name: order_to_customer
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [id]
                cardinality: ManyToOne
            """;

    @Nested
    @DisplayName("评分")
    class Scoring {

        @Test
        @DisplayName("干净的模型得 100 分，可用")
        void healthyModelScores100() {
            var h = ModelHealth.of(load(HEALTHY), lint(HEALTHY));

            assertThat(h.score()).isEqualTo(100);
            assertThat(h.usable()).isTrue();
            assertThat(h.failing()).isEmpty();
        }

        @Test
        @DisplayName("缺基数：分数掉到 65，且判定为不可用")
        void missingCardinalityDropsScoreAndBlocks() {
            String yaml = HEALTHY.replace("cardinality: ManyToOne\n", "");

            var h = ModelHealth.of(load(yaml), lint(yaml));

            // 35 分的基数项没过 = 65 分。这个数字本身不重要，
            // 重要的是它足够低、且 usable() 为 false。
            assertThat(h.score()).isEqualTo(65);
            assertThat(h.usable()).as("缺基数的模型不能放心查").isFalse();
            assertThat(h.blocking()).isEqualTo(1);
        }

        @Test
        @DisplayName("只缺说明：分数掉下来，但仍然可用")
        void missingDescriptionsStillUsable() {
            // 每个 description 前面带上它的缩进层级，避免子串互相误伤
            // —— "    description: ..." 也是 "      description: ..." 的子串
            String yaml = HEALTHY
                    .replace("\n    description: 订单事实表\n", "\n")
                    .replace("\n    description: 客户维度\n", "\n")
                    .replace("\n      description: 成交金额\n", "\n");

            var h = ModelHealth.of(load(yaml), lint(yaml));

            assertThat(h.usable()).as("说明缺失不影响正确性").isTrue();
            assertThat(h.score()).isLessThan(100);
            assertThat(h.score()).isGreaterThan(80);
        }

        @Test
        @DisplayName("权重合计正好 100 —— 否则「缺一项 35 分」就不再等于「掉 35 分」")
        void weightsSumTo100() {
            var h = ModelHealth.of(load(HEALTHY), lint(HEALTHY));

            assertThat(h.checks().stream().mapToInt(ModelHealth.Check::weight).sum())
                    .isEqualTo(100);
        }

        @Test
        @DisplayName("同样的文档永远得到同样的分数")
        void deterministic() {
            var a = ModelHealth.of(load(HEALTHY), lint(HEALTHY));
            var b = ModelHealth.of(load(HEALTHY), lint(HEALTHY));

            assertThat(a.score()).isEqualTo(b.score());
            assertThat(a.checks()).extracting(ModelHealth.Check::id)
                    .containsExactlyElementsOf(
                            b.checks().stream().map(ModelHealth.Check::id).toList());
        }
    }

    @Nested
    @DisplayName("检查项")
    class Checks {

        @Test
        @DisplayName("每个检查项只有一个固定权重，不随状态变")
        void weightsAreFixed() {
            // 早年概念检查按「悬空 / 叶子」返回不同权重（20 / 5），
            // 那让两个模型的分数不可比。拆成两个检查项后权重才是固定的。
            String withLeaf = HEALTHY;
            var h = ModelHealth.of(load(withLeaf), lint(withLeaf));

            var conceptChecks = h.checks().stream()
                    .filter(c -> c.id().startsWith("concept_"))
                    .toList();
            assertThat(conceptChecks)
                    .extracting(ModelHealth.Check::id)
                    .containsExactly("concept_dangling", "concept_leaf");
        }

        @Test
        @DisplayName("失败的检查项排在前面，且阻断项优先")
        void failingFirst() {
            String yaml = HEALTHY
                    .replace("cardinality: ManyToOne\n", "")
                    .replace("    description: 订单事实表\n", "");

            var h = ModelHealth.of(load(yaml), lint(yaml));

            assertThat(h.checks().get(0).pass()).isFalse();
            assertThat(h.checks().get(0).severity())
                    .as("第一个该报的是阻断项，不是「缺说明」这种小事")
                    .isEqualTo(ModelLint.Severity.BLOCKING);
        }

        @Test
        @DisplayName("没过的检查项必须列得出具体位置")
        void failedCheckMustNameItems() {
            assertThatThrownBy(() -> new ModelHealth.Check(
                    "x", "标题", "原因", false, List.of(), 10,
                    ModelLint.Severity.QUALITY))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("没有列出具体位置");
        }

        @Test
        @DisplayName("dataset 没写说明会被点名")
        void datasetWithoutDescriptionNamed() {
            String yaml = HEALTHY.replace("    description: 客户维度\n", "");

            var h = ModelHealth.of(load(yaml), lint(yaml));
            var check = h.checks().stream()
                    .filter(c -> c.id().equals("dataset_description"))
                    .findFirst().orElseThrow();

            assertThat(check.pass()).isFalse();
            assertThat(check.detail()).containsExactly("customers");
        }
    }

    // ── helpers ──

    private static SemanticModel load(String yaml) {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    yaml.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 没有本体时体检不带概念类检查。 */
    private static List<ModelLint.Finding> lint(String yaml) {
        return ModelLint.check(load(yaml));
    }
}
