package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.dto.CommentCreateRequest;
import com.liusongbo.cairn.web.dto.OwnerSaveRequest;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import com.liusongbo.cairn.web.http.RequestValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("治理服务")
class GovernanceServiceTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: retail
            datasets:
              - name: orders
                source: s.orders
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: amount
                    expression: {sql: amount}
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                  - name: refund
                    expression: {sql: SUM(amount)}
            """;

    private ServiceTestSupport.Wiring w;
    private GovernanceService service;

    @BeforeEach
    void setUp() throws Exception {
        var ds = TestDataSources.h2("govsvc");
        TestDb.initSchema(ds);
        w = ServiceTestSupport.wiring(ds);
        // 发布 retail 模型，供责任人保存与对账使用
        var created = w.modelService().createModel("retail", "零售", "test");
        w.modelService().updateDraft(created.draftId(),
                new com.liusongbo.cairn.web.dto.UpdateDraftRequest(MODEL, 1, "test"));
        w.modelService().publish(created.draftId(),
                new com.liusongbo.cairn.web.dto.PublishRequest("test", null));
        service = w.governanceService();
    }

    private static SemanticModel model() {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private OwnerSaveRequest save(String metric, String owner, Integer rev) {
        return new OwnerSaveRequest("retail", metric, owner, null, null, null, null, rev, "ops");
    }

    @Nested
    @DisplayName("指标责任人")
    class Owners {

        @Test
        @DisplayName("第一次保存是插入 rev=1，带对的 rev 更新成功")
        void insertAndUpdate() {
            var first = service.saveOwner(save("revenue", "alice", null));
            assertThat(first.get("rev")).isEqualTo(1);
            assertThat(first.get("owner")).isEqualTo("alice");

            var second = service.saveOwner(save("revenue", "carol", 1));
            assertThat(second.get("owner")).isEqualTo("carol");
            assertThat(second.get("rev")).isEqualTo(2);
        }

        @Test
        @DisplayName("rev 不对时冲突，不覆盖别人刚做的修改")
        void staleRevConflicts() {
            service.saveOwner(save("revenue", "alice", null));
            service.saveOwner(save("revenue", "bob", 1));
            assertThatThrownBy(() -> service.saveOwner(save("revenue", "eve", 1)))
                    .isInstanceOf(OptimisticLockConflictException.class);
            var list = (List<?>) service.listOwners(false).get("owners");
            assertThat(((Map<?, ?>) list.get(0)).get("owner")).isEqualTo("bob");
        }

        @Test
        @DisplayName("全空字段被拒，只填复核周期可行，负数被拒")
        void fieldValidation() {
            assertThatThrownBy(() -> service.saveOwner(save("revenue", null, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("至少填一项");
            assertThatThrownBy(() -> service.saveOwner(new OwnerSaveRequest("retail", "revenue",
                    "a", null, null, -1, null, null, "ops")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("负数");
            var ok = service.saveOwner(new OwnerSaveRequest("retail", "revenue",
                    null, null, null, 30, null, null, "ops"));
            assertThat(ok.get("reviewDays")).isEqualTo(30);
            assertThat(ok.get("overdue")).isEqualTo(false);
        }

        @Test
        @DisplayName("对账：指标还在正常，指标不存在是孤儿（saveOwner 先拦截）")
        void reconcileOrphans() {
            service.saveOwner(save("revenue", "alice", null));
            assertThatThrownBy(() -> service.saveOwner(save("gone_metric", "bob", null)))
                    .isInstanceOf(RequestValidationException.class)
                    .hasMessageContaining("没有指标");
            // 绕过校验直接写孤儿：通过 mapper 造数据
            var row = new com.liusongbo.cairn.web.entity.CairnMetricOwner();
            row.setModelName("retail");
            row.setMetricName("gone_metric");
            row.setOwner("bob");
            row.setRev(1);
            row.setUpdatedBy("ops");
            row.setUpdatedAt(Instant.now());
            TestDb.mapper(w.ds(), com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper.class).insert(row);

            var out = service.listOwners(true);
            assertThat((List<?>) out.get("owners")).hasSize(1);
            assertThat((List<?>) out.get("orphans")).hasSize(1);
        }

        @Test
        @DisplayName("删除一条；再删返回 404")
        void delete() {
            service.saveOwner(save("revenue", "alice", null));
            service.deleteOwner("retail", "revenue");
            assertThatThrownBy(() -> service.deleteOwner("retail", "revenue"))
                    .isInstanceOf(RequestValidationException.class);
        }
    }

    @Nested
    @DisplayName("协作评论")
    class Comments {

        @Test
        @DisplayName("追加后按时间正序读回；不同主体隔离")
        void addAndList() {
            service.addComment(new CommentCreateRequest("model:retail", "第一条", "alice"));
            service.addComment(new CommentCreateRequest("model:retail", "第二条", "bob"));
            service.addComment(new CommentCreateRequest("metric:retail.revenue", "指标级", "c"));

            var list = (List<?>) service.listComments("model:retail").get("comments");
            assertThat(list.stream().map(o -> (Object) ((Map<?, ?>) o).get("body")).toList())
                    .containsExactly("第一条", "第二条");
            assertThat((List<?>) service.listComments("metric:retail.revenue").get("comments"))
                    .hasSize(1);
        }

        @Test
        @DisplayName("按模型取时含它的指标评论，不含别的模型")
        void forModelIncludesMetrics() {
            service.addComment(new CommentCreateRequest("model:retail", "模型级", "a"));
            service.addComment(new CommentCreateRequest("metric:retail.revenue", "指标级", "b"));
            service.addComment(new CommentCreateRequest("metric:finance.margin", "别的模型", "c"));

            var comments = (List<?>) service.commentsForModel("retail").get("comments");
            assertThat(comments).hasSize(2);
        }

        @Test
        @DisplayName("主体拼错、空正文、超长正文都拒绝")
        void validation() {
            assertThatThrownBy(() -> service.addComment(
                    new CommentCreateRequest("retail", "内容", "a")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.addComment(
                    new CommentCreateRequest("model:retail", "   ", "a")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("body");
            assertThatThrownBy(() -> service.addComment(
                    new CommentCreateRequest("model:retail", "x".repeat(4001), "a")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型说明");
        }

        @Test
        @DisplayName("漏写作者记为 anonymous")
        void anonymousAuthor() {
            var c = service.addComment(new CommentCreateRequest("model:retail", "内容", null));
            assertThat(c.get("author")).isEqualTo("anonymous");
        }
    }

    @Test
    @DisplayName("model() 测试辅助可用")
    void helper() {
        assertThat(model().metrics()).containsKey("revenue");
    }
}
