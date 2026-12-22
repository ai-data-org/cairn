package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.dto.CreateOntologyRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import com.liusongbo.cairn.web.http.RequestValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("本体服务")
class OntologyServiceTest {

    private static final String VALID = """
            name: dept
            ontology:
              - {concept: Dept, type: EntityType}
              - {concept: TechDept, type: EntityType, extends: [Dept]}
              - {concept: RndDept, type: EntityType, extends: [TechDept]}
            """;

    private DataSource ds;
    private ServiceTestSupport.Wiring w;
    private OntologyService service;

    @BeforeEach
    void setUp() throws Exception {
        ds = TestDataSources.h2("ontosvc");
        TestDb.initSchema(ds);
        w = ServiceTestSupport.wiring(ds);
        service = w.ontologyService();
    }

    @Nested
    @DisplayName("版本")
    class Versions {

        @Test
        @DisplayName("建本体后可以加草稿")
        void createDraft() {
            var created = service.createOntology(new CreateOntologyRequest("dept", "组织层级", "alice"));
            long draftId = ((Number) created.get("draftId")).longValue();
            assertThat(((Number) created.get("id")).longValue()).isPositive();
            var v = service.getOntologyVersion(draftId);
            assertThat(v.get("status")).isEqualTo("DRAFT");
            assertThat(v.get("versionNo")).isEqualTo(1);
        }

        @Test
        @DisplayName("已发布的版本不能改")
        void publishedImmutable() {
            var created = service.createOntology(new CreateOntologyRequest("dept", null, "alice"));
            long id = ((Number) created.get("id")).longValue();
            var v = service.createOntologyDraft("dept", VALID, "alice");
            long vid = ((Number) v.get("id")).longValue();
            service.publish(vid, new PublishRequest("alice", null));
            assertThatThrownBy(() -> service.updateOntologyDraft(vid,
                    new UpdateDraftRequest(VALID, 1, "alice")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不可变");
            assertThat(id).isPositive();
        }

        @Test
        @DisplayName("发布新版本时旧的转 ARCHIVED")
        void oldArchived() {
            service.createOntology(new CreateOntologyRequest("dept", null, "a"));
            var v1 = service.createOntologyDraft("dept", VALID, "a");
            service.publish(((Number) v1.get("id")).longValue(), new PublishRequest("a", null));
            var v2 = service.createOntologyDraft("dept", VALID, "b");
            service.publish(((Number) v2.get("id")).longValue(), new PublishRequest("b", null));

            assertThat(service.getOntologyVersion(((Number) v1.get("id")).longValue()).get("status"))
                    .isEqualTo("ARCHIVED");
            var list = service.listOntologies();
            var ontologies = (java.util.List<?>) list.get("ontologies");
            var item = (java.util.Map<?, ?>) ontologies.get(0);
            assertThat(item.get("publishedVersionId")).isEqualTo(((Number) v2.get("id")).longValue());
        }

        @Test
        @DisplayName("乐观锁：rev 不匹配冲突")
        void optimisticLock() {
            var created = service.createOntology(new CreateOntologyRequest("dept", null, "alice"));
            var v = service.createOntologyDraft("dept", VALID, "alice");
            long vid = ((Number) v.get("id")).longValue();
            service.updateOntologyDraft(vid, new UpdateDraftRequest(VALID, 1, "alice"));
            assertThatThrownBy(() -> service.updateOntologyDraft(vid,
                    new UpdateDraftRequest(VALID, 1, "bob")))
                    .isInstanceOf(OptimisticLockConflictException.class);
            assertThat(created).containsKey("id");
        }
    }

    @Nested
    @DisplayName("校验与命名")
    class Validation {

        @Test
        @DisplayName("带环的本体在存草稿时拒绝")
        void cycleRejected() {
            service.createOntology(new CreateOntologyRequest("dept", null, "a"));
            assertThatThrownBy(() -> service.createOntologyDraft("dept", """
                    name: cyclic
                    ontology:
                      - {concept: A, type: EntityType, extends: [B]}
                      - {concept: B, type: EntityType, extends: [A]}
                    """, "alice"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("环");
        }

        @Test
        @DisplayName("本体名限 ASCII，重名被拒绝")
        void nameRules() {
            assertThatThrownBy(() -> service.createOntology(new CreateOntologyRequest("本体", null, "a")))
                    .isInstanceOf(IllegalArgumentException.class);
            service.createOntology(new CreateOntologyRequest("dept", null, "a"));
            assertThatThrownBy(() -> service.createOntology(new CreateOntologyRequest("dept", null, "a")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("已存在");
        }

        @Test
        @DisplayName("没有草稿时 published 为空")
        void noPublishedInitially() {
            service.createOntology(new CreateOntologyRequest("dept", null, "a"));
            service.createOntologyDraft("dept", VALID, "a");
            var item = (java.util.Map<?, ?>) ((java.util.List<?>) service.listOntologies().get("ontologies")).get(0);
            assertThat(item.get("published")).isEqualTo(false);
        }
    }

    @Nested
    @DisplayName("列表页统计与生效本体")
    class StatsAndActive {

        @Test
        @DisplayName("未发布的本体概念数为 0，发布后为已发布版本概念数")
        void conceptCounts() {
            service.createOntology(new CreateOntologyRequest("dept", null, "a"));
            var v = service.createOntologyDraft("dept", VALID, "a");
            var item = (java.util.Map<?, ?>) ((java.util.List<?>) service.listOntologies().get("ontologies")).get(0);
            assertThat(((Number) item.get("conceptCount")).longValue()).isEqualTo(0L);
            assertThat(((Number) item.get("draftCount")).longValue()).isEqualTo(2L);

            service.publish(((Number) v.get("id")).longValue(), new PublishRequest("a", null));
            var item2 = (java.util.Map<?, ?>) ((java.util.List<?>) service.listOntologies().get("ontologies")).get(0);
            assertThat(((Number) item2.get("conceptCount")).longValue()).isEqualTo(3L);
        }

        @Test
        @DisplayName("latestPublished 取最近发布，不是名字排序第一个")
        void latestPublishedPicksMostRecent() throws Exception {
            service.createOntology(new CreateOntologyRequest("alpha", null, "a"));
            service.createOntology(new CreateOntologyRequest("beta", null, "a"));
            var alpha = service.createOntologyDraft("alpha", VALID.replace("name: dept", "name: alpha"), "a");
            var beta = service.createOntologyDraft("beta", VALID.replace("name: dept", "name: beta"), "a");
            service.publish(((Number) alpha.get("id")).longValue(), new PublishRequest("a", null));
            Thread.sleep(1100);
            service.publish(((Number) beta.get("id")).longValue(), new PublishRequest("a", null));

            var latest = com.liusongbo.cairn.web.config.CairnConfig.activeOntology(
                    TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnOntologyMapper.class),
                    TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper.class),
                    new com.liusongbo.cairn.web.config.CairnProperties(
                            null, null, null, null, null, null, null, null));
            assertThat(latest.enabled()).isTrue();
            assertThat(latest.ontology().name()).isEqualTo("beta");
        }

        @Test
        @DisplayName("删除生效本体被拒")
        void deleteActiveRejected() {
            service.createOntology(new CreateOntologyRequest("dept", null, "a"));
            var v = service.createOntologyDraft("dept", VALID, "a");
            service.publish(((Number) v.get("id")).longValue(), new PublishRequest("a", null));
            // 模拟运行时认为当前生效
            w.ontologyRuntime().setActive(w.ontologyRuntime().active(), true);
            assertThatThrownBy(() -> service.deleteOntology("dept"))
                    .isInstanceOf(RequestValidationException.class)
                    .hasMessageContaining("生效");
        }
    }
}
