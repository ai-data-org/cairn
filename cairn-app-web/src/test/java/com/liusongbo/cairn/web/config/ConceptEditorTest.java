package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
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
 * 概念归属文本编辑的测试。见 ADR-0015。
 *
 * <p>这一组最该验的是**「不该动的地方没被动」** —— 注释、格式、其他字段。
 * 只验「概念写进去了」是不够的：重新序列化也能做到那个，
 * 而它会把注释全丢掉。
 */
@DisplayName("概念归属编辑")
class ConceptEditorTest {

    /** 带注释的文档 —— 注释是这些测试的重点。 */
    private static final String DOC = """
            version: "0.3.0.dev0"
            name: m
            datasets:
              # 订单表。这一行注释必须保留
              - name: orders
                source: dw.orders
                primary_key: [order_id]
                fields:
                  # 部门列 —— 源库里叫 dept_cd
                  - name: dept
                    expression: {sql: dept_cd}
                    datatype: String
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
            """;

    private static SemanticModel load(String doc) {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    doc.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    @DisplayName("注释与格式")
    class Preservation {

        @Test
        @DisplayName("加概念后注释全部保留")
        void commentsPreserved() {
            var out = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));

            assertThat(out)
                    .as("注释是用户写的决策理由，不能被编辑抹掉")
                    .contains("# 订单表。这一行注释必须保留")
                    .contains("# 部门列 —— 源库里叫 dept_cd");
        }

        @Test
        @DisplayName("没改的字段一字节不动")
        void untouchedFieldsIdentical() {
            var out = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));

            assertThat(out).contains(
                    "      - name: amount\n"
                            + "        expression: {sql: amount}\n"
                            + "        datatype: Decimal");
        }

        @Test
        @DisplayName("没有改动时返回原字符串 —— 不做无谓的格式化")
        void noChangeReturnsSame() {
            var out = ConceptEditor.apply(DOC, List.of());

            assertThat(out).isSameAs(DOC);
        }

        @Test
        @DisplayName("清除不存在的概念时不改文档")
        void clearNonExistentIsNoop() {
            var out = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", null)));

            assertThat(out).isEqualTo(DOC);
        }
    }

    @Nested
    @DisplayName("设置概念")
    class Setting {

        @Test
        @DisplayName("写进去后能解析，且概念归属正确")
        void writtenAndParsable() {
            var out = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));

            var model = load(out);
            var field = model.dataset("orders").orElseThrow().field("dept");
            assertThat(field.concept()).isEqualTo("Dept");
        }

        @Test
        @DisplayName("缩进跟随字段所在层级")
        void indentFollowsContext() {
            var out = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));

            // 缩进要对齐**同级的键**，不是对齐 `name` 的值。
            // 做法：直接比 nonportable_extensions 与 datatype 两行的前导空格数
            var lines = out.split("\n");
            String extLine = null;
            String dtLine = null;
            for (String l : lines) {
                if (l.contains("nonportable_extensions:")) extLine = l;
                if (l.contains("datatype: String")) dtLine = l;
            }
            assertThat(extLine).isNotNull();
            assertThat(dtLine).isNotNull();
            int extIndent = extLine.length() - extLine.stripLeading().length();
            int dtIndent = dtLine.length() - dtLine.stripLeading().length();
            assertThat(extIndent)
                    .as("缩进要与同级键对齐。扩展：" + extLine + " / 同级：" + dtLine)
                    .isEqualTo(dtIndent);
        }

        @Test
        @DisplayName("改成另一个概念会替换掉旧的，不会叠加")
        void replaceExisting() {
            var once = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));
            var twice = ConceptEditor.apply(once, List.of(
                    new ConceptEditor.Change("orders", "dept", "Branch")));

            assertThat(twice).doesNotContain("Dept");
            assertThat(load(twice).dataset("orders").orElseThrow()
                    .field("dept").concept()).isEqualTo("Branch");
        }

        @Test
        @DisplayName("非法概念名被拒绝，而不是清洗成一个中间态")
        void illegalConceptNameRejected() {
            // 试过「删掉非法字符」：结果是 Depteviltrue —— 既不是原名也不是
            // 拒绝，用户看到的不是他填的东西，且没有任何提示。
            assertThatThrownBy(() -> ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept\n  evil: true"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("标识符");
        }

        @Test
        @DisplayName("数字开头也不是合法概念名")
        void conceptNameCannotStartWithDigit() {
            assertThatThrownBy(() -> ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "1Dept"))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("清除概念")
    class Clearing {

        @Test
        @DisplayName("设了再清除，回到没有概念")
        void setThenClear() {
            var set = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));
            var cleared = ConceptEditor.apply(set, List.of(
                    new ConceptEditor.Change("orders", "dept", null)));

            assertThat(load(cleared).dataset("orders").orElseThrow()
                    .field("dept").concept()).isNull();
        }

        @Test
        @DisplayName("清除后文档仍可解析")
        void stillParsable() {
            var set = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept")));
            var cleared = ConceptEditor.apply(set, List.of(
                    new ConceptEditor.Change("orders", "dept", null)));

            assertThat(load(cleared)).isNotNull();
        }
    }

    @Nested
    @DisplayName("多处同时改")
    class MultipleChanges {

        @Test
        @DisplayName("两个字段同时设概念 —— 从后往前改，偏移不失效")
        void twoFieldsAtOnce() {
            var out = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept"),
                    new ConceptEditor.Change("orders", "amount", "Money")));

            var ds = load(out).dataset("orders").orElseThrow();
            assertThat(ds.field("dept").concept()).isEqualTo("Dept");
            assertThat(ds.field("amount").concept()).isEqualTo("Money");
        }

        @Test
        @DisplayName("改后面的字段不影响前面字段的概念")
        void laterChangeDoesNotDisturbEarlier() {
            // 先只改 amount
            var onlyAmount = ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "amount", "Money")));
            // 再两个一起改
            var both = ConceptEditor.apply(onlyAmount, List.of(
                    new ConceptEditor.Change("orders", "dept", "Dept"),
                    new ConceptEditor.Change("orders", "amount", "Money")));

            var ds = load(both).dataset("orders").orElseThrow();
            assertThat(ds.field("amount").concept()).isEqualTo("Money");
            assertThat(ds.field("dept").concept()).isEqualTo("Dept");
        }
    }

    @Nested
    @DisplayName("拒绝")
    class Rejection {

        @Test
        @DisplayName("字段不存在时报错，不是静默跳过")
        void unknownField() {
            assertThatThrownBy(() -> ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("orders", "no_such_field", "Dept"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("no_such_field");
        }

        @Test
        @DisplayName("dataset 不存在时报错")
        void unknownDataset() {
            assertThatThrownBy(() -> ConceptEditor.apply(DOC, List.of(
                    new ConceptEditor.Change("no_such_ds", "dept", "Dept"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("no_such_ds");
        }

        @Test
        @DisplayName("文档解析不了时报错")
        void unparsableDoc() {
            assertThatThrownBy(() -> ConceptEditor.apply("not: a: valid: doc",
                    List.of(new ConceptEditor.Change("a", "b", "C"))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
