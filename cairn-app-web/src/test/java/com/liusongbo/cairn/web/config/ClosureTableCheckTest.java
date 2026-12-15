package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布前的闭包表校验。
 *
 * <h2>这组测试守的是什么</h2>
 *
 * <p>闭包表坏了**不会报错**，只会让层级查询的结果变小。所以校验必须真的
 * 在真库上跑一遍那些能独立判定的性质 —— 自反行、覆盖度 —— 而不是
 * 只看「表存在、列存在」。
 *
 * <p>这里用真 H2：SQL 形状（LEFT JOIN + IS NULL、NOT EXISTS）本身就容易写错，
 * 用 mock 验不了。
 */
@DisplayName("闭包表校验")
class ClosureTableCheckTest {

    private Connection conn;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:h2:mem:closure" + System.nanoTime(),
                "sa", "");
        try (Statement s = conn.createStatement()) {
            s.execute("CREATE TABLE depts (dept_id VARCHAR(16) PRIMARY KEY, parent_id VARCHAR(16))");
            s.execute("INSERT INTO depts VALUES ('d1',NULL),('d2','d1'),('d3','d2')");
            s.execute("CREATE TABLE dept_closure (ancestor VARCHAR(16), descendant VARCHAR(16))");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null) {
            conn.close();
        }
    }

    private void fill(String values) throws Exception {
        try (Statement s = conn.createStatement()) {
            s.execute("DELETE FROM dept_closure");
            s.execute("INSERT INTO dept_closure VALUES " + values);
        }
    }

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: closure_check
            datasets:
              - name: depts
                source: depts
                primary_key: [dept_id]
                fields:
                  - name: dept_id
                    expression: {sql: dept_id}
                    datatype: String
                  - name: parent_id
                    expression: {sql: parent_id}
                    datatype: String
            relationships:
              - name: dept_parent
                from: depts
                to: depts
                from_columns: [parent_id]
                to_columns: [dept_id]
                cardinality: ManyToOne
                nonportable_extensions:
                  - vendor_name: cairn
                    data:
                      hierarchy: Dept
                      closure:
                        table: dept_closure
                        ancestor: ancestor
                        descendant: descendant
            """;

    private static SemanticModel model() throws Exception {
        return OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<closure>");
    }

    @Nested
    @DisplayName("通过")
    class Passing {

        @Test
        @DisplayName("完整的闭包表：每个节点都有自反行与祖先链")
        void completeClosurePasses() throws Exception {
            fill("('d1','d1'),('d1','d2'),('d1','d3'),('d2','d2'),('d2','d3'),('d3','d3')");

            var r = ClosureTableCheck.check(model(), conn);

            assertThat(r.skipped()).isFalse();
            assertThat(r.ok()).isTrue();
        }

        @Test
        @DisplayName("没有闭包声明的模型不产生任何检查")
        void noClosureNoProblems() throws Exception {
            String plain = MODEL.replaceAll("(?s)\\s+closure:.*descendant: descendant", "");
            var m = OssieLoader.load(new ByteArrayInputStream(
                    plain.getBytes(StandardCharsets.UTF_8)), "<plain>");
            assertThat(m.relationships().get(0).hasClosure()).isFalse();

            var r = ClosureTableCheck.check(m, conn);
            assertThat(r.ok()).isTrue();
            assertThat(r.problems()).isEmpty();
        }
    }

    @Nested
    @DisplayName("拒绝")
    class Failing {

        @Test
        @DisplayName("缺自反行 —— 筛到那个节点会得到空集")
        void missingReflexiveIsRejected() throws Exception {
            // d3 没有 (d3,d3)：筛「d3 子树」会返回空，而它自己是存在数据的
            fill("('d1','d1'),('d1','d2'),('d1','d3'),('d2','d2'),('d2','d3')");

            var r = ClosureTableCheck.check(model(), conn);

            assertThat(r.ok()).isFalse();
            assertThat(r.problems()).singleElement().satisfies(p -> {
                assertThat(p.kind()).isEqualTo(ClosureTableCheck.Problem.Kind.MISSING_REFLEXIVE);
                assertThat(p.detail()).contains("d3");
                assertThat(p.fix()).contains("ancestor = descendant = 节点自己");
            });
        }

        @Test
        @DisplayName("只存直接父子 —— 深层祖孙查不到，结果小一整截")
        void directOnlyIsRejected() throws Exception {
            // 只有 (d1,d2) 与 (d2,d3)，缺 (d1,d3) 与所有自反行
            fill("('d1','d2'),('d2','d3')");

            var r = ClosureTableCheck.check(model(), conn);

            assertThat(r.ok()).isFalse();
            // 三条节点都缺自反行
            assertThat(r.problems().get(0).kind())
                    .isEqualTo(ClosureTableCheck.Problem.Kind.MISSING_REFLEXIVE);
        }

        @Test
        @DisplayName("新节点完全没进闭包表 —— 报 UNCOVERED，不混成缺自反行")
        void uncoveredNodeIsRejected() throws Exception {
            fill("('d1','d1'),('d2','d2'),('d3','d3')");
            try (Statement s = conn.createStatement()) {
                s.execute("INSERT INTO depts VALUES ('d4','d1')");
            }

            var r = ClosureTableCheck.check(model(), conn);

            assertThat(r.ok()).isFalse();
            assertThat(r.problems()).singleElement().satisfies(p -> {
                assertThat(p.kind()).isEqualTo(ClosureTableCheck.Problem.Kind.UNCOVERED);
                assertThat(p.detail()).contains("d4");
            });
        }

        @Test
        @DisplayName("同一个坏节点只报一次 —— 缺自反行不重复报已整行缺席的节点")
        void reflexiveReportExcludesUncoveredNodes() throws Exception {
            // d3 有行但缺 (d3,d3)；d4 一行都没有
            fill("('d1','d1'),('d1','d2'),('d1','d3'),('d2','d2'),('d2','d3')");
            try (Statement s = conn.createStatement()) {
                s.execute("INSERT INTO depts VALUES ('d4','d1')");
            }

            var r = ClosureTableCheck.check(model(), conn);

            assertThat(r.problems()).hasSize(2);
            assertThat(r.problems().get(0).kind())
                    .isEqualTo(ClosureTableCheck.Problem.Kind.UNCOVERED);
            assertThat(r.problems().get(0).detail()).contains("d4").doesNotContain("d3");
            assertThat(r.problems().get(1).kind())
                    .isEqualTo(ClosureTableCheck.Problem.Kind.MISSING_REFLEXIVE);
            assertThat(r.problems().get(1).detail()).contains("d3").doesNotContain("d4");
        }

        @Test
        @DisplayName("闭包表不存在 —— 一查就报 MISSING_TABLE，而不是让查询去炸")
        void missingTableIsRejected() throws Exception {
            try (Statement s = conn.createStatement()) {
                s.execute("DROP TABLE dept_closure");
            }

            var r = ClosureTableCheck.check(model(), conn);

            assertThat(r.ok()).isFalse();
            assertThat(r.problems()).singleElement().satisfies(p -> {
                assertThat(p.kind()).isEqualTo(ClosureTableCheck.Problem.Kind.MISSING_TABLE);
                assertThat(p.detail()).contains("dept_closure");
            });
        }
    }

    @Nested
    @DisplayName("跳过而不是误判")
    class Skipping {

        @Test
        @DisplayName("没有连接 —— 说清楚没验，不当成失败")
        void noConnectionSkips() throws Exception {
            var r = ClosureTableCheck.check(model(), null);

            assertThat(r.skipped()).isTrue();
            assertThat(r.ok()).isTrue();
            assertThat(r.reason()).contains("无法校验");
        }
    }
}
