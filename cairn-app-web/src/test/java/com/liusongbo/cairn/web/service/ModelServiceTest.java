package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.dto.CreateModelResponse;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.entity.CairnModelVersion;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("模型服务")
class ModelServiceTest {

    private static final String VALID_MODEL = """
            version: "0.3.0.dev0"
            name: m
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private DataSource ds;
    private ServiceTestSupport.Wiring w;
    private ModelService service;
    private StoreBackedProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        ds = TestDataSources.h2("modelsvc");
        TestDb.reset(ds);
        w = ServiceTestSupport.wiring(ds);
        service = w.modelService();
        provider = new StoreBackedProvider(w.models(), w.versions());
    }

    @Nested
    @DisplayName("默认模型")
    class Initial {

        @Test
        @DisplayName("建表后有 default 模型和一个草稿")
        void seedsDefaultModel() {
            var list = service.listModels(null, null, null, null);
            assertThat(list.models()).extracting("name").contains("default");
            var def = service.listVersions("default");
            assertThat(def.versions()).hasSize(1);
        }

        @Test
        @DisplayName("初始没有已发布版本")
        void nothingPublishedInitially() {
            var list = service.listModels(null, null, null, null);
            assertThat(list.models()).allMatch(m -> !m.published());
            assertThat(provider.current("default")).isEmpty();
        }
    }

    @Nested
    @DisplayName("版本与发布")
    class Versions {

        @Test
        @DisplayName("建模型会同时建初始草稿")
        void createModelWithDraft() {
            CreateModelResponse r = service.createModel("sales", "销售", "alice");
            assertThat(r.id()).isPositive();
            assertThat(r.draftId()).isPositive();
            assertThat(service.listVersions("sales").versions()).hasSize(1);
        }

        @Test
        @DisplayName("已发布的版本不能修改")
        void publishedImmutable() {
            var created = service.createModel("m", "说明", "alice");
            service.publish(created.draftId(), new PublishRequest("alice", "首版"));
            var draft = service.getVersion(created.draftId());
            assertThatThrownBy(() -> service.updateDraft(draft.id(),
                    new UpdateDraftRequest(VALID_MODEL, draft.rev(), "alice")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不可变");
        }

        @Test
        @DisplayName("发布新版本时旧的转 ARCHIVED，不删除")
        void oldArchivedNotDeleted() {
            var created = service.createModel("m", "说明", "alice");
            var first = created.draftId();
            var v1 = service.updateDraft(first,
                    new UpdateDraftRequest(VALID_MODEL, 1, "alice"));
            service.publish(first, new PublishRequest("alice", null));

            var d2 = service.createDraft("m", VALID_MODEL, "bob");
            service.publish(d2.id(), new PublishRequest("bob", null));

            var list = service.listVersions("m").versions();
            assertThat(list).hasSize(2);
            assertThat(list.stream().filter(v -> v.id() == first).findFirst().orElseThrow().status())
                    .isEqualTo("ARCHIVED");
            assertThat(list.stream().filter(v -> v.id() == d2.id()).findFirst().orElseThrow().status())
                    .isEqualTo("PUBLISHED");
            assertThat(v1.rev()).isEqualTo(2);
        }

        @Test
        @DisplayName("rev 不匹配时冲突，成功修改后 rev 递增")
        void optimisticLock() {
            var created = service.createModel("m", "说明", "alice");
            var v = service.getVersion(created.draftId());
            var updated = service.updateDraft(v.id(), new UpdateDraftRequest(VALID_MODEL, 1, "alice"));
            assertThat(updated.rev()).isEqualTo(2);
            assertThatThrownBy(() -> service.updateDraft(v.id(),
                    new UpdateDraftRequest(VALID_MODEL, 1, "bob")))
                    .isInstanceOf(OptimisticLockConflictException.class)
                    .hasMessageContaining("已被他人修改");
        }

        @Test
        @DisplayName("坏文档在创建/更新草稿时拒绝")
        void invalidDocRejected() {
            var created = service.createModel("m", "说明", "alice");
            assertThatThrownBy(() -> service.createDraft("m", "not: a: valid: model", "a"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.updateDraft(created.draftId(),
                    new UpdateDraftRequest("{\"broken\": true}", 1, "a")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("模型名与统计")
    class NamingAndStats {

        @Test
        @DisplayName("模型名限 ASCII，合法名字可以建")
        void nameRules() {
            assertThatThrownBy(() -> service.createModel("模型", "说明", "a"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("字母开头");
            assertThatThrownBy(() -> service.createModel("has space", "说明", "a"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(service.createModel("sales_v2", "销售", "a").id()).isPositive();
        }

        @Test
        @DisplayName("列表统计计数草稿与已发布，最后改动人取时间最新")
        void stats() throws Exception {
            var a = service.createModel("aaa", "说明", "zed");
            Thread.sleep(20);
            service.updateDraft(a.draftId(),
                    new UpdateDraftRequest(VALID_MODEL.replace("name: m", "name: aaa"), 1, "alice"));
            service.publish(a.draftId(), new PublishRequest("alice", null));
            service.createDraft("aaa", VALID_MODEL.replace("name: m", "name: aaa"), "bob");

            var list = service.listModels("aaa", null, null, null);
            var view = list.models().stream().filter(m -> m.name().equals("aaa")).findFirst().orElseThrow();
            assertThat(view.versionCount()).isEqualTo(2);
            assertThat(view.draftCount()).isEqualTo(1);
            assertThat(view.published()).isTrue();
            assertThat(view.lastUpdatedBy()).isEqualTo("bob");
            assertThat(list.totals().published()).isGreaterThanOrEqualTo(1);
        }

        @Test
        @DisplayName("没有版本的模型统计为零，而不是缺席")
        void modelWithoutVersions() {
            // 新建模型必有占位草稿；这里验证 listModels 包含无发布模型
            var created = service.createModel("bare", "说明", "a");
            var view = service.listModels(null, "unpublished", null, null).models().stream()
                    .filter(m -> m.id() == created.id()).findFirst().orElseThrow();
            assertThat(view.versionCount()).isEqualTo(1);
            assertThat(view.published()).isFalse();
        }
    }

    @Nested
    @DisplayName("StoreBackedProvider 缓存")
    class ProviderCache {

        @Test
        @DisplayName("发布后可取到；同一版本重复取只解析一次")
        void cachedOnce() {
            var created = service.createModel("m", "说明", "a");
            service.updateDraft(created.draftId(), new UpdateDraftRequest(VALID_MODEL, 1, "a"));
            service.publish(created.draftId(), new PublishRequest("a", null));
            var p = new StoreBackedProvider(w.models(), w.versions());
            for (int i = 0; i < 10; i++) {
                assertThat(p.current("m")).isPresent();
            }
            assertThat(p.parseCount()).isEqualTo(1);
            assertThat(p.publishedModelNames()).contains("m");
        }

        @Test
        @DisplayName("发布新版本后缓存键不同，重新解析一次")
        void newVersionInvalidates() {
            var created = service.createModel("m", "说明", "a");
            service.updateDraft(created.draftId(), new UpdateDraftRequest(VALID_MODEL, 1, "a"));
            service.publish(created.draftId(), new PublishRequest("a", null));
            var p = new StoreBackedProvider(w.models(), w.versions());
            p.current("m");

            var d2 = service.createDraft("m", VALID_MODEL, "b");
            service.publish(d2.id(), new PublishRequest("b", null));
            p.current("m");
            assertThat(p.parseCount()).isEqualTo(2);
        }

        @Test
        @DisplayName("不存在的模型返回空，不抛异常")
        void unknownModel() {
            assertThat(provider.current("no_such_model")).isEmpty();
        }
    }
}
