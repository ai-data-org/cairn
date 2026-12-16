package com.liusongbo.cairn.web.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 评论的测试。两条核心契约：
 *
 * <ol>
 *   <li><b>主体串严格解析</b> —— 拼错就拒绝。接受一个拼错的主体，
 *       等于写了一条谁也找不到的评论</li>
 *   <li><b>追加式</b> —— 没有 update / delete 方法可用</li>
 * </ol>
 */
@DisplayName("协作评论")
class CommentStoreTest {

    private javax.sql.DataSource ds;
    private CairnCommentRepository comments;

    @BeforeEach
    void setUp() throws Exception {
        ds = TestDataSources.h2("comment");
        TestRepositories.initSchema(ds);
        comments = TestRepositories.comments(ds);
    }


    @Nested
    @DisplayName("主体解析")
    class Subjects {

        @Test
        @DisplayName("三种前缀都认得")
        void parsesAllThree() {
            assertThat(CairnCommentRepository.Subject.parse("model:retail").serialize())
                    .isEqualTo("model:retail");
            assertThat(CairnCommentRepository.Subject.parse("metric:retail.revenue").serialize())
                    .isEqualTo("metric:retail.revenue");
            assertThat(CairnCommentRepository.Subject.parse("version:42").serialize())
                    .isEqualTo("version:42");
        }

        @Test
        @DisplayName("指标主体要能拆出模型名与指标名")
        void metricSplitsModelAndName() {
            var s = CairnCommentRepository.Subject.parse("metric:retail.revenue");

            assertThat(s.type()).isEqualTo(CairnCommentRepository.Subject.Type.METRIC);
            assertThat(s.model()).isEqualTo("retail");
            assertThat(s.metric()).isEqualTo("revenue");
        }

        @Test
        @DisplayName("指标名里带点也能拆 —— 按最后一个点切")
        void metricWithDots() {
            // 模型名不会带点（它是标识符），所以最后一个点是分隔符
            var s = CairnCommentRepository.Subject.parse("metric:retail.booked_revenue.v2");

            assertThat(s.model()).isEqualTo("retail");
            assertThat(s.metric()).isEqualTo("booked_revenue.v2");
        }

        @Test
        @DisplayName("拼错要拒绝，不能尽力而为")
        void rejectsMalformed() {
            assertThatThrownBy(() -> CairnCommentRepository.Subject.parse("retail"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CairnCommentRepository.Subject.parse("nope:x"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未知的评论对象类型");
            assertThatThrownBy(() -> CairnCommentRepository.Subject.parse("metric:retail"))
                    .as("指标主体缺指标名")
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> CairnCommentRepository.Subject.parse("version:abc"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不是数字");
        }
    }

    @Nested
    @DisplayName("追加与读取")
    class Adding {

        @Test
        @DisplayName("追加后能按时间正序读回 —— 最早的在上面，像对话")
        void chronological() throws Exception {
            comments.add("model:retail", "第一条", "alice");
            comments.add("model:retail", "第二条", "bob");

            var list = comments.list("model:retail");

            assertThat(list).extracting(com.liusongbo.cairn.web.entity.CairnComment::getBody)
                    .containsExactly("第一条", "第二条");
            assertThat(list).extracting(com.liusongbo.cairn.web.entity.CairnComment::getAuthor)
                    .containsExactly("alice", "bob");
        }

        @Test
        @DisplayName("不同主体的评论互不串台")
        void subjectsIsolated() throws Exception {
            comments.add("model:retail", "模型级", "a");
            comments.add("metric:retail.revenue", "指标级", "b");

            assertThat(comments.list("model:retail")).hasSize(1);
            assertThat(comments.list("metric:retail.revenue")).hasSize(1);
        }

        @Test
        @DisplayName("按模型取时，含它的指标与版本的评论")
        void forModelIncludesMetrics() throws Exception {
            comments.add("model:retail", "模型级", "a");
            comments.add("metric:retail.revenue", "指标级", "b");
            comments.add("metric:finance.margin", "别的模型", "c");

            var all = comments.forModel("retail");

            assertThat(all).extracting(com.liusongbo.cairn.web.entity.CairnComment::getBody)
                    .containsExactlyInAnyOrder("模型级", "指标级");
        }

        @Test
        @DisplayName("空正文拒绝")
        void emptyBodyRejected() {
            assertThatThrownBy(() -> comments.add("model:retail", "   ", "a"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不能为空");
        }

        @Test
        @DisplayName("漏写作者时记为 anonymous，而不是空字符串")
        void anonymousAuthor() throws Exception {
            var c = comments.add("model:retail", "内容", null);

            assertThat(c.getAuthor()).isEqualTo("anonymous");
        }

        @Test
        @DisplayName("超长正文拒绝，并指出该写哪")
        void tooLong() {
            String huge = "x".repeat(4001);
            assertThatThrownBy(() -> comments.add("model:retail", huge, "a"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型说明");
        }
    }
}
