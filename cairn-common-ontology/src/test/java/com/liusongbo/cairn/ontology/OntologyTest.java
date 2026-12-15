package com.liusongbo.cairn.ontology;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 本体层的测试。见 ADR-0013。
 *
 * <p>核心是**闭包方向**：往下展开，不往上。方向反了不会报错，
 * 只会让「按技术体系筛选」查出零行 —— 而那是静默的错误结果。
 */
@DisplayName("本体层")
class OntologyTest {

    private static Ontology load(String yaml) {
        try {
            return Ontology.load(new ByteArrayInputStream(
                    yaml.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** DoD：Dept → TechDept → RndDept 三层。 */
    private static final String DEPT = """
            name: dept
            ontology:
              - concept: Dept
                type: EntityType
                description: 部门
              - concept: TechDept
                type: EntityType
                extends: [Dept]
              - concept: RndDept
                type: EntityType
                extends: [TechDept]
              - concept: SalesDept
                type: EntityType
                extends: [Dept]
            """;

    @Nested
    @DisplayName("闭包方向")
    class Closure {

        @Test
        @DisplayName("父概念的闭包包含所有后代")
        void parentIncludesDescendants() {
            var o = load(DEPT);

            assertThat(o.closureOf("Dept"))
                    .containsExactlyInAnyOrder("Dept", "TechDept", "RndDept", "SalesDept");
        }

        @Test
        @DisplayName("中间概念的闭包包含自己与后代，不含父")
        void middleIncludesSelfAndChildren() {
            var o = load(DEPT);

            assertThat(o.closureOf("TechDept"))
                    .as("按技术体系筛选要含研发部，但不该含 Dept 自己")
                    .containsExactlyInAnyOrder("TechDept", "RndDept");
        }

        @Test
        @DisplayName("叶子概念的闭包只有自己")
        void leafIsSelfOnly() {
            var o = load(DEPT);

            assertThat(o.closureOf("RndDept")).containsExactly("RndDept");
        }

        @Test
        @DisplayName("不认识的概念返回自己 —— 没声明不等于报错")
        void unknownConceptIsSelf() {
            var o = load(DEPT);

            assertThat(o.closureOf("NotDeclared"))
                    .as("模型里的字段可能没在木体里声明，那只是没有继承关系")
                    .containsExactly("NotDeclared");
        }

        @Test
        @DisplayName("多重继承：闭包合并所有分支")
        void multipleInheritance() {
            var o = load("""
                    name: multi
                    ontology:
                      - concept: A
                        type: EntityType
                      - concept: B
                        type: EntityType
                      - concept: C
                        type: EntityType
                      - concept: D
                        type: EntityType
                        extends: [A, B]
                      - concept: E
                        type: EntityType
                        extends: [D, C]
                    """);

            assertThat(o.closureOf("A")).containsExactlyInAnyOrder("A", "D", "E");
            assertThat(o.closureOf("B")).containsExactlyInAnyOrder("B", "D", "E");
            assertThat(o.closureOf("C")).containsExactlyInAnyOrder("C", "E");
        }

        @Test
        @DisplayName("菱形继承不会重复")
        void diamondNoDuplicates() {
            var o = load("""
                    name: diamond
                    ontology:
                      - concept: Root
                        type: EntityType
                      - concept: Left
                        type: EntityType
                        extends: [Root]
                      - concept: Right
                        type: EntityType
                        extends: [Root]
                      - concept: Leaf
                        type: EntityType
                        extends: [Left, Right]
                    """);

            assertThat(o.closureOf("Root"))
                    .as("Leaf 通过两条路径到达，但闭包是集合")
                    .containsExactlyInAnyOrder("Root", "Left", "Right", "Leaf");
        }
    }

    @Nested
    @DisplayName("环检测")
    class Cycles {

        @Test
        @DisplayName("直接环被拒绝")
        void directCycle() {
            assertThatThrownBy(() -> load("""
                    name: cyclic
                    ontology:
                      - concept: A
                        type: EntityType
                        extends: [B]
                      - concept: B
                        type: EntityType
                        extends: [A]
                    """))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("环");
        }

        @Test
        @DisplayName("间接环被拒绝")
        void indirectCycle() {
            assertThatThrownBy(() -> load("""
                    name: cyclic
                    ontology:
                      - concept: A
                        type: EntityType
                        extends: [C]
                      - concept: B
                        type: EntityType
                        extends: [A]
                      - concept: C
                        type: EntityType
                        extends: [B]
                    """))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("环");
        }

        @Test
        @DisplayName("自环被拒绝")
        void selfCycle() {
            assertThatThrownBy(() -> load("""
                    name: cyclic
                    ontology:
                      - concept: A
                        type: EntityType
                        extends: [A]
                    """))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("环");
        }
    }

    @Nested
    @DisplayName("约束")
    class Constraints {

        @Test
        @DisplayName("约束被读出来，但不自动应用")
        void constraintsAreExposed() {
            var o = load("""
                    name: amount
                    ontology:
                      - concept: Amount
                        type: ValueType
                        extends: [Decimal]
                        requires:
                          - "Amount > 0"
                    """);

            assertThat(o.constraintsOf("Amount")).containsExactly("Amount > 0");
        }

        @Test
        @DisplayName("allConstraintsOf 含从父概念继承的约束")
        void inheritsConstraints() {
            var o = load("""
                    name: chain
                    ontology:
                      - concept: PositiveAmount
                        type: ValueType
                        extends: [Decimal]
                        requires: ["PositiveAmount > 0"]
                      - concept: Money
                        type: ValueType
                        extends: [PositiveAmount]
                        requires: ["Money <= 1000000"]
                    """);

            assertThat(o.allConstraintsOf("Money"))
                    .as("子概念继承父概念的约束")
                    .containsExactlyInAnyOrder("PositiveAmount > 0", "Money <= 1000000");
            assertThat(o.constraintsOf("Money"))
                    .as("constraintsOf 只给自身的")
                    .containsExactly("Money <= 1000000");
        }

        @Test
        @DisplayName("没有约束时返回空，不返回 null")
        void noConstraints() {
            var o = load(DEPT);
            assertThat(o.constraintsOf("Dept")).isEmpty();
            assertThat(o.allConstraintsOf("Dept")).isEmpty();
        }
    }

    @Nested
    @DisplayName("校验")
    class Validation {

        @Test
        @DisplayName("父概念不存在时报错")
        void missingParent() {
            assertThatThrownBy(() -> load("""
                    name: broken
                    ontology:
                      - concept: A
                        type: EntityType
                        extends: [Ghost]
                    """))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Ghost")
                    .hasMessageContaining("不存在");
        }

        @Test
        @DisplayName("Ossie 内置类型不需要声明 —— 不当成缺失")
        void builtInTypesAllowed() {
            var o = load("""
                    name: builtin
                    ontology:
                      - concept: Code
                        type: ValueType
                        extends: [String]
                        requires: ["LENGTH(Code) <= 3"]
                      - concept: Amount
                        type: ValueType
                        extends: [Decimal]
                    """);

            assertThat(o.hasConcept("Code")).isTrue();
            assertThat(o.constraintsOf("Code")).hasSize(1);
        }

        @Test
        @DisplayName("概念重名被拒绝")
        void duplicateConcept() {
            assertThatThrownBy(() -> load("""
                    name: dup
                    ontology:
                      - concept: A
                        type: EntityType
                      - concept: A
                        type: EntityType
                    """))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重名");
        }
    }

    @Nested
    @DisplayName("官方示例")
    class OfficialExamples {

        @Test
        @DisplayName("SAP Business Partner 能加载 —— 含值类型与约束")
        void loadsSapExample() throws Exception {
            var o = Ontology.loadResource("sap_business_partner.ontology.yaml");

            assertThat(o.concepts()).isNotEmpty();
            // 这个示例里有 BusinessPartnerCategory，带一个闭集约束
            assertThat(o.constraintsOf("BusinessPartnerCategory"))
                    .isNotEmpty();
        }

        @Test
        @DisplayName("Flights 能加载")
        void loadsFlightsExample() throws Exception {
            var o = Ontology.loadResource("flights.ontology.yaml");

            assertThat(o.concepts()).isNotEmpty();
            // 至少有一个概念有子类型（不然这个示例的层级是假的）
            assertThat(o.conceptsWithChildren())
                    .as("示例里应当有真实的继承层级")
                    .isPositive();
        }
    }

    @Nested
    @DisplayName("空本体")
    class Empty {

        @Test
        @DisplayName("空本体的闭包退化成自己")
        void emptyClosureIsSelf() {
            var o = Ontology.empty();

            assertThat(o.closureOf("Anything")).containsExactly("Anything");
            assertThat(o.concepts()).isEmpty();
        }
    }
}
