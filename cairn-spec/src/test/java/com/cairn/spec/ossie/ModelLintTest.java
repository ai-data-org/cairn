package com.cairn.spec.ossie;

import com.cairn.spec.model.SemanticModel;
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

    private SemanticModel load(String yaml) {
        try {
            return OssieLoader.load(new java.io.ByteArrayInputStream(
                    yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
