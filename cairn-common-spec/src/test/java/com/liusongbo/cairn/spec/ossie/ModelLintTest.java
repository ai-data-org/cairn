package com.liusongbo.cairn.spec.ossie;

import com.liusongbo.cairn.spec.model.SemanticModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模型体检的测试。
 *
 * <p>它是 ADR-0003 拒绝策略的对价:拒绝得更严,就必须有更好的排查工具。
 */
@DisplayName("模型体检")
class ModelLintTest {

    @Test
    @DisplayName("Ossie 官方 TPCDS 示例:每条关系都缺基数,全部被指出")
    void findsAllMissingInTpcds() throws IOException {
        SemanticModel m = OssieLoader.loadResource("ossie/tpcds_semantic_model.yaml");

        List<ModelLint.Finding> findings = ModelLint.check(m);

        assertThat(findings)
                .as("官方示例一个 cardinality 都没写,这正说明 ADR-0003 的必要性")
                .isNotEmpty();
        // 每条发现都要说清是哪个关系
        assertThat(findings).allSatisfy(f -> {
            assertThat(f.relationship()).isNotBlank();
            assertThat(f.problem()).contains("cardinality");
        });
    }

    @Test
    @DisplayName("to_columns 覆盖 to 的主键时,给出 ManyToOne 建议")
    void suggestsManyToOneWhenToColumnsCoverPrimaryKey() throws IOException {
        SemanticModel m = OssieLoader.loadResource("ossie/tpcds_semantic_model.yaml");

        List<ModelLint.Finding> findings = ModelLint.check(m);
        // store_sales_to_customer: to_columns=[c_customer_sk] 是 customer 的主键
        var customerFinding = findings.stream()
                .filter(f -> f.relationship().equals("store_sales_to_customer"))
                .findFirst()
                .orElseThrow();

        assertThat(customerFinding.suggested())
                .as("能确定性推断的那条要给建议,而不是空着")
                .isNotNull()
                .contains("ManyToOne");
    }

    @Test
    @DisplayName("两个模型都不缺基数时,体检干净")
    void cleanModelHasNoFindings() {
        String yaml = """
                version: "0.3.0.dev0"
                name: clean
                datasets:
                  - name: orders
                    source: s.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: customer_id
                        expression: {sql: customer_id}
                  - name: customers
                    source: s.customers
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
        SemanticModel m = load(yaml);

        assertThat(ModelLint.check(m)).isEmpty();
    }

    @Test
    @DisplayName("同一个关系只报一次,不因正反两条边而重复")
    void reportsEachRelationshipOnce() {
        String yaml = """
                version: "0.3.0.dev0"
                name: dup
                datasets:
                  - name: a
                    source: s.a
                    primary_key: [id]
                    fields: [{name: id, expression: {sql: id}}]
                  - name: b
                    source: s.b
                    primary_key: [id]
                    fields: [{name: id, expression: {sql: id}}]
                relationships:
                  - name: a_to_b
                    from: a
                    to: b
                    from_columns: [id]
                    to_columns: [id]
                """;
        SemanticModel m = load(yaml);

        List<ModelLint.Finding> findings = ModelLint.check(m);
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).relationship()).isEqualTo("a_to_b");
    }

    // ── 概念归属（带闭包时才有这一类检查）──

    private static final String CONCEPT_MODEL = """
            version: "0.3.0.dev0"
            name: c
            datasets:
              - name: orders
                source: s.orders
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: root_dept
                    expression: {sql: d1}
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: Dept}
                  - name: leaf_dept
                    expression: {sql: d2}
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {concept: SalesDept}
            """;

    /** 测试用闭包：Dept -> {TechDept, SalesDept}，SalesDept 无子类型。 */
    private static final com.liusongbo.cairn.spec.ir.ConceptClosure ORG = c -> switch (c) {
        case "Dept" -> java.util.Set.of("Dept", "TechDept", "SalesDept");
        case "TechDept" -> java.util.Set.of("TechDept");
        default -> c == null ? java.util.Set.of() : java.util.Set.of(c);
    };

    @Test
    @DisplayName("字段挂在叶子概念上会被提示 —— 那个概念不会展开")
    void leafConceptOwnershipFlagged() {
        var findings = ModelLint.check(load(CONCEPT_MODEL), ORG);

        assertThat(findings)
                .extracting(ModelLint.Finding::relationship)
                .as("应当只点名叶子那个字段，根概念那个是对的")
                .containsExactly("orders.leaf_dept");
    }

    @Test
    @DisplayName("概念不在本体里时，提示「找不到」而不是「没有子类型」")
    void unknownConceptHasItsOwnFinding() {
        // 这两件事要分清楚：前者是「本体还没建这个概念」，后者是
        // 「概念建了但它没有子类型」。混成一句话，用户会去改一个本来没错的字段。
        //
        // 判「不在本体里」必须传**概念清单**：ConceptClosure 对未知概念返回
        // {自己}，与「叶子概念」无法区分。这个测试早先用一个「返回空集」的
        // 闭包来模拟未知概念 —— 那让旧实现「碰巧」通过，掩盖了真实缺陷。
        var findings = ModelLint.check(load(CONCEPT_MODEL),
                ORG, java.util.Set.of("Dept", "TechDept"));  // 本体重没有 SalesDept

        var leaf = findings.stream()
                .filter(f -> f.relationship().equals("orders.leaf_dept"))
                .findFirst().orElseThrow();
        assertThat(leaf.problem()).contains("找不到").doesNotContain("没有子类型");
        assertThat(leaf.suggested()).contains("本体");
    }

    @Test
    @DisplayName("不带闭包时不查概念归属 —— 没有本体的部署不该看到这条")
    void noClosureNoConceptFindings() {
        assertThat(ModelLint.check(load(CONCEPT_MODEL)))
                .as("空模型没有关系，也就没有基数问题")
                .isEmpty();
    }

    @Test
    @DisplayName("提示里说清「不会展开」而不是含糊的「配置有问题」")
    void findingExplainsWhy() {
        var f = ModelLint.check(load(CONCEPT_MODEL), ORG).get(0);
        assertThat(f.problem()).contains("不会展开");
        assertThat(f.suggested()).as("要给出可执行的下一步").isNotBlank();
    }

    private SemanticModel load(String yaml) {
        try {
            return OssieLoader.load(new java.io.ByteArrayInputStream(
                    yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
