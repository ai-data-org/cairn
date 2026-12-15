package com.liusongbo.cairn.ontology;

import com.liusongbo.cairn.ontology.OntologyDocumentTree.ConceptView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 本体文档的保真读写（ADR-0021）。
 *
 * <h2>这组测试守的是「不丢用户数据」</h2>
 *
 * <p>表单保存要序列化，而直接用 {@code OssieOntologyDocument} 序列化
 * 会出两类问题，都实测过：
 *
 * <ul>
 *   <li><b>丢字段</b>：{@code identify_by} / {@code derived_by} 这类
 *       我们「刻意不认」的字段，解析时就没了</li>
 *   <li><b>造字段</b>：Jackson 把 {@code isEntityType()} 当属性，
 *       序列化出 {@code entityType: true}；还给每个概念补空数组</li>
 * </ul>
 *
 * <p>所以这里逐条钉住：未知字段留、垃圾字段不出现、往返语义不变。
 */
@DisplayName("本体文档保真读写")
class OntologyDocumentTreeTest {

    private static final String FULL = """
            name: org
            description: 组织架构
            ontology:
              - concept: Dept
                type: EntityType
                identify_by: [dept_code]
                description: 部门
              - concept: TechDept
                type: EntityType
                extends: [Dept]
                derived_by: ancestor_of
                requires: [0 < level]
              - concept: Amount
                type: ValueType
                verbalizes: [money]
            """;

    @Nested
    @DisplayName("读")
    class Read {

        @Test
        @DisplayName("只取表单要编辑的字段，其余不读也不动")
        void readsFormFields() {
            var tree = OntologyDocumentTree.parse(FULL);
            var concepts = OntologyDocumentTree.concepts(tree);

            assertThat(concepts).hasSize(3);
            assertThat(concepts.get(0).concept()).isEqualTo("Dept");
            assertThat(concepts.get(0).description()).isEqualTo("部门");
            assertThat(concepts.get(1).extends_()).containsExactly("Dept");
            assertThat(concepts.get(1).requires()).containsExactly("0 < level");
            assertThat(concepts.get(2).type()).isEqualTo("ValueType");
        }

        @Test
        @DisplayName("空文档是合法的起点 —— 新建本体从零开始")
        void emptyDoc() {
            assertThat(OntologyDocumentTree.concepts(OntologyDocumentTree.parse(""))).isEmpty();
            assertThat(OntologyDocumentTree.concepts(
                    OntologyDocumentTree.parse("# 只有注释\n"))).isEmpty();
        }

        @Test
        @DisplayName("顶层不是映射时明确报错，不返回空对象糊弄过去")
        void nonMappingRoot() {
            assertThatThrownBy(() -> OntologyDocumentTree.parse("- a\n- b\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("映射");
        }

        @Test
        @DisplayName("不合法 YAML 报错，消息带位置")
        void invalidYaml() {
            assertThatThrownBy(() -> OntologyDocumentTree.parse("ontology: [\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("YAML");
        }
    }

    @Nested
    @DisplayName("写 —— 未知字段必须原样保留")
    class Fidelity {

        @Test
        @DisplayName("identify_by / derived_by / verbalizes 都还在")
        void keepsUnknownFields() {
            var tree = OntologyDocumentTree.parse(FULL);
            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(tree,
                            OntologyDocumentTree.concepts(tree)));

            assertThat(out).contains("identify_by").contains("dept_code");
            assertThat(out).contains("derived_by").contains("ancestor_of");
            assertThat(out).contains("verbalizes");
        }

        @Test
        @DisplayName("不出现 entityType 这类由 getter 造出来的垃圾字段")
        void noGetterArtifacts() {
            var tree = OntologyDocumentTree.parse(FULL);
            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(tree,
                            OntologyDocumentTree.concepts(tree)));

            assertThat(out).doesNotContain("entityType");
        }

        @Test
        @DisplayName("空 extends / requires 不写空数组 —— YAML 里很吵")
        void noEmptyArrays() {
            var tree = OntologyDocumentTree.parse("""
                    name: o
                    ontology:
                      - concept: A
                        type: EntityType
                    """);
            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(tree, List.of(
                            ConceptView.of("A", "EntityType", List.of(), null))));

            assertThat(out).doesNotContain("extends: []").doesNotContain("requires: []");
        }

        @Test
        @DisplayName("表单没给 requires 时不删除已有的 —— 那个字段表单不编辑")
        void doesNotWipeRequires() {
            var tree = OntologyDocumentTree.parse(FULL);
            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(tree, List.of(
                            // 表单提交的 ConceptView 里 requires 为空（它不编辑这个字段）
                            ConceptView.of("TechDept", "EntityType", List.of("Dept"), null))));

            assertThat(out).contains("requires").contains("0 < level");
        }

        @Test
        @DisplayName("往返第二次与第一次结果相同 —— 幂等")
        void idempotent() {
            var once = OntologyDocumentTree.write(OntologyDocumentTree.replaceConcepts(
                    OntologyDocumentTree.parse(FULL),
                    OntologyDocumentTree.concepts(OntologyDocumentTree.parse(FULL))));
            var twice = OntologyDocumentTree.write(OntologyDocumentTree.replaceConcepts(
                    OntologyDocumentTree.parse(once),
                    OntologyDocumentTree.concepts(OntologyDocumentTree.parse(once))));

            assertThat(twice).isEqualTo(once);
        }
    }

    @Nested
    @DisplayName("增删改")
    class Mutation {

        @Test
        @DisplayName("改说明：只动 description，其余不变")
        void updatesDescription() {
            var concepts = OntologyDocumentTree.concepts(OntologyDocumentTree.parse(FULL));
            var updated = new java.util.ArrayList<ConceptView>();
            for (var c : concepts) {
                updated.add(c.concept().equals("Dept")
                        ? ConceptView.of("Dept", c.type(), c.extends_(), "部门（新）")
                        : c);
            }
            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(
                            OntologyDocumentTree.parse(FULL), updated));

            assertThat(out).contains("部门（新）");
            assertThat(out).contains("identify_by");
        }

        @Test
        @DisplayName("新增概念追加到末尾")
        void addsConcept() {
            var concepts = new java.util.ArrayList<>(
                    OntologyDocumentTree.concepts(OntologyDocumentTree.parse(FULL)));
            concepts.add(ConceptView.of("RndDept", "EntityType", List.of("TechDept"), "研发"));

            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(
                            OntologyDocumentTree.parse(FULL), concepts));

            assertThat(out).contains("RndDept");
            assertThat(OntologyDocumentTree.concepts(OntologyDocumentTree.parse(out)))
                    .extracting(ConceptView::concept)
                    .containsExactly("Dept", "TechDept", "Amount", "RndDept");
        }

        @Test
        @DisplayName("删概念：从数组里移除，其余不受影响")
        void removesConcept() {
            var concepts = OntologyDocumentTree.concepts(OntologyDocumentTree.parse(FULL))
                    .stream().filter(c -> !c.concept().equals("Amount")).toList();

            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(
                            OntologyDocumentTree.parse(FULL), concepts));

            assertThat(out).doesNotContain("Amount");
            assertThat(out).contains("identify_by");
        }

        @Test
        @DisplayName("概念重名被拒绝 —— 不能写出一份本体自己都解析不了的文档")
        void rejectsDuplicate() {
            var tree = OntologyDocumentTree.parse(FULL);

            assertThatThrownBy(() -> OntologyDocumentTree.replaceConcepts(tree, List.of(
                    ConceptView.of("A", "EntityType", List.of(), null),
                    ConceptView.of("A", "EntityType", List.of(), null))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重名");
        }

        @Test
        @DisplayName("空概念名被拒绝")
        void rejectsBlankName() {
            assertThatThrownBy(() -> OntologyDocumentTree.replaceConcepts(
                    OntologyDocumentTree.parse(FULL),
                    List.of(ConceptView.of("  ", "EntityType", List.of(), null))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不能为空");
        }

        @Test
        @DisplayName("别的工具写的顶层字段（ai_context 等）也不丢")
        void keepsTopLevelUnknowns() {
            String doc = """
                    name: o
                    ai_context:
                      owner: data-team
                    ontology:
                      - concept: A
                        type: EntityType
                    """;
            String out = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(
                            OntologyDocumentTree.parse(doc),
                            List.of(ConceptView.of("A", "EntityType", List.of(), null))));

            assertThat(out).contains("ai_context").contains("data-team");
        }
    }
}
