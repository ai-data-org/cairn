package com.liusongbo.cairn.spec.ossie;

import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.model.SemanticModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 概念归属的引用关系，以及「概念不存在」这类 lint 发现。
 *
 * <h2>这组测试守的是一个曾经失效的检查</h2>
 *
 * <p>旧代码用 {@code !closure.closureOf(c).contains(c)} 判断「概念不存在」。
 * 但 {@code ConceptClosure} 对未知概念**返回 {@code {自己}}**，所以那个条件
 * 恒为 false —— 「概念在本体里找不到」这类发现从来没报出来过。
 *
 * <p>修法是让调用方传概念清单：窄接口分不清「未知」与「叶子」，
 * 而清单能分清。这里逐条钉住这个行为。
 */
@DisplayName("概念引用")
class ConceptReferencesTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: refs
            datasets:
              - name: orders
                source: t_orders
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: dept
                    expression: {sql: dept}
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: Dept}
                  - name: team
                    expression: {sql: team}
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: TechDept}
                  - name: typo
                    expression: {sql: typo}
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: TypoDept}
                  - name: plain
                    expression: {sql: plain}
            """;

    /** 本体认识 Dept 与 TechDept，不认识 TypoDept。 */
    private static final Set<String> KNOWN = Set.of("Dept", "TechDept");

    private SemanticModel model;

    @BeforeEach
    void setUp() throws Exception {
        model = OssieLoader.load(
                new ByteArrayInputStream(MODEL.getBytes(StandardCharsets.UTF_8)), "<refs>");
    }

    @Nested
    @DisplayName("byConcept / counts")
    class Grouping {

        @Test
        @DisplayName("按概念分组，没有归属的字段不出现")
        void groups() {
            var byConcept = ConceptReferences.byConcept(model);

            assertThat(byConcept).containsOnlyKeys("Dept", "TechDept", "TypoDept");
            assertThat(byConcept.get("Dept"))
                    .extracting(ConceptReferences.Reference::name)
                    .containsExactly("orders.dept");
        }

        @Test
        @DisplayName("计数按概念汇总，用于 UI 的引用列")
        void counts() {
            assertThat(ConceptReferences.counts(model))
                    .containsEntry("Dept", 1)
                    .containsEntry("TypoDept", 1)
                    .doesNotContainKey("plain");
        }

        @Test
        @DisplayName("同一概念被多个字段引用时计数累加")
        void countsSum() throws Exception {
            var m = OssieLoader.load(new ByteArrayInputStream("""
                    version: "0.3.0.dev0"
                    name: multi
                    datasets:
                      - name: a
                        source: t_a
                        primary_key: [id]
                        fields:
                          - name: x
                            expression: {sql: x}
                            nonportable_extensions:
                              - vendor_name: cairn
                                data: {concept: Dept}
                          - name: y
                            expression: {sql: y}
                            nonportable_extensions:
                              - vendor_name: cairn
                                data: {concept: Dept}
                    """.getBytes(StandardCharsets.UTF_8)), "<multi>");

            assertThat(ConceptReferences.counts(m)).containsEntry("Dept", 2);
        }
    }

    @Nested
    @DisplayName("dangling —— 指向本体里不存在的概念")
    class Dangling {

        @Test
        @DisplayName("拼错的概念被识别为悬空")
        void findsTypo() {
            var dangling = ConceptReferences.dangling(model, KNOWN);

            assertThat(dangling).extracting(ConceptReferences.Reference::name)
                    .containsExactly("orders.typo");
        }

        @Test
        @DisplayName("概念对得上时没有悬空")
        void noneWhenAllKnown() {
            assertThat(ConceptReferences.dangling(model, Set.of(
                    "Dept", "TechDept", "TypoDept"))).isEmpty();
        }

        @Test
        @DisplayName("没有本体（null）不算悬空 —— 模型可以不用本体")
        void nullIsNotDangling() {
            assertThat(ConceptReferences.dangling(model, null)).isEmpty();
        }

        @Test
        @DisplayName("空概念集不等于「没有本体」—— 启用了本体但没有任何概念，则全部悬空")
        void emptyOntologyMeansEverythingDangling() {
            // 语义只留一种：「没有本体」用 null 表示，由调用方决定不调用；
            // 「本体已启用但没有概念」用空集表示，此时声明了概念就是悬空。
            // 上一版把两者混为一谈，导致发布放行、体检报错。
            assertThat(ConceptReferences.dangling(model, Set.of()))
                    .extracting(ConceptReferences.Reference::name)
                    .containsExactly("orders.dept", "orders.team", "orders.typo");
        }
    }

    @Nested
    @DisplayName("impactOnPublish —— 新本体发布后哪些已发布模型会悬空")
    class Impact {

        @Test
        @DisplayName("按模型分组，每个字段带概念名 —— 只说字段名不够修")
        void groupsByModelWithConcept() {
            var published = java.util.Map.of("sales", model);

            var impact = ConceptReferences.impactOnPublish(published, Set.of("Dept"));

            assertThat(impact).containsOnlyKeys("sales");
            assertThat(impact.get("sales")).anySatisfy(r -> {
                assertThat(r.name()).isEqualTo("orders.typo");
                assertThat(r.concept()).isEqualTo("TypoDept");
            });
        }

        @Test
        @DisplayName("全部概念都在新本体里 → 空影响面")
        void noImpact() {
            var impact = ConceptReferences.impactOnPublish(
                    java.util.Map.of("sales", model), Set.of("Dept", "TechDept", "TypoDept"));

            assertThat(impact).isEmpty();
        }

        @Test
        @DisplayName("没有已发布模型 → 空影响面")
        void noModels() {
            assertThat(ConceptReferences.impactOnPublish(
                    java.util.Map.of(), Set.of())).isEmpty();
        }

        @Test
        @DisplayName("多个模型分别报告，互不干扰")
        void multipleModels() {
            var impact = ConceptReferences.impactOnPublish(
                    java.util.Map.of("sales", model, "finance", model),
                    Set.of("Dept"));

            assertThat(impact).containsOnlyKeys("sales", "finance");
            assertThat(impact.get("sales")).hasSize(2);  // TypoDept + TechDept 都被删了
        }
    }

    @Nested
    @DisplayName("ModelLint：概念存在性检查")
    class Lint {

        /** 模拟本体：Dept 有子类型 TechDept，其余概念没有。 */
        private final ConceptClosure closure = c -> switch (c) {
            case "Dept" -> Set.of("Dept", "TechDept");
            case "TechDept", "TypoDept" -> Set.of(c);
            default -> Set.of(c);
        };

        @Test
        @DisplayName("传概念清单时，拼错的概念报「找不到」而不是「没有子类型」")
        void reportsMissingWhenKnownListGiven() {
            var findings = ModelLint.check(model, KNOWN);

            assertThat(findings).anySatisfy(f -> {
                assertThat(f.relationship()).isEqualTo("orders.typo");
                assertThat(f.problem()).contains("找不到");
            });
        }

        @Test
        @DisplayName("带闭包与清单时，两类问题分别报对")
        void distinguishesMissingFromLeaf() {
            var findings = ModelLint.check(model, closure, KNOWN);

            // TypoDept 不在清单里 → 「找不到」
            assertThat(findings).anySatisfy(f -> {
                assertThat(f.relationship()).isEqualTo("orders.typo");
                assertThat(f.problem()).contains("找不到");
            });
            // TechDept 在清单里但没有子类型 → 「不会展开」
            assertThat(findings).anySatisfy(f -> {
                assertThat(f.relationship()).isEqualTo("orders.team");
                assertThat(f.problem()).contains("没有子类型");
            });
            // Dept 有子类型 → 不报
            assertThat(findings).noneMatch(f -> f.relationship().equals("orders.dept"));
        }

        @Test
        @DisplayName("只给闭包时不会误报「找不到」—— 窄接口分不清，只能报「没有子类型」")
        void closureOnlyCannotClaimMissing() {
            var findings = ModelLint.check(model, closure);

            assertThat(findings).noneMatch(f -> f.problem().contains("找不到"));
            assertThat(findings).anyMatch(f -> f.relationship().equals("orders.typo"));
        }

        @Test
        @DisplayName("没有本体时概念检查整类跳过，不误报")
        void noOntologySkipsConceptChecks() {
            assertThat(ModelLint.check(model, (Set<String>) null))
                    .noneMatch(f -> f.relationship().startsWith("orders."));
            assertThat(ModelLint.check(model, null, null))
                    .noneMatch(f -> f.relationship().startsWith("orders."));
        }

        @Test
        @DisplayName("关系基数检查在三种重载下都保留")
        void relationshipCheckSurvives() throws Exception {
            var withBadRelation = OssieLoader.load(new ByteArrayInputStream("""
                    version: "0.3.0.dev0"
                    name: r
                    datasets:
                      - name: a
                        source: t_a
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                      - name: b
                        source: t_b
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                    relationships:
                      - name: a_b
                        from: a
                        to: b
                        from_columns: [id]
                        to_columns: [id]
                    """.getBytes(StandardCharsets.UTF_8)), "<r>");

            assertThat(ModelLint.check(withBadRelation))
                    .anyMatch(f -> f.relationship().equals("a_b"));
            assertThat(ModelLint.check(withBadRelation, KNOWN))
                    .anyMatch(f -> f.relationship().equals("a_b"));
            assertThat(ModelLint.check(withBadRelation, closure, KNOWN))
                    .anyMatch(f -> f.relationship().equals("a_b"));
        }
    }
}
