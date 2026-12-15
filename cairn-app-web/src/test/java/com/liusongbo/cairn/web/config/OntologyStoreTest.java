package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.Ontology;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 本体存储的测试。见 ADR-0014。
 *
 * <p>与 {@link ModelStore} 的规则一致（版本不可变、乐观锁、发布切指针），
 * 但有它自己的校验：**本体不能有环**。
 */
@DisplayName("本体存储")
class OntologyStoreTest {

    private OntologyStore store;

    private static final String VALID = """
            name: dept
            ontology:
              - {concept: Dept, type: EntityType}
              - {concept: TechDept, type: EntityType, extends: [Dept]}
              - {concept: RndDept, type: EntityType, extends: [TechDept]}
            """;

    @BeforeEach
    void setUp() throws Exception {
        Connection conn = DriverManager.getConnection(
                "jdbc:h2:mem:onto" + System.nanoTime()
                        + ";DB_CLOSE_DELAY=-1;MODE=MySQL", "sa", "");
        // 建本体需要的两张表
        try (Statement s = conn.createStatement()) {
            s.execute("""
                    CREATE TABLE cairn_ontology (
                      id BIGINT AUTO_INCREMENT PRIMARY KEY,
                      name VARCHAR(128) NOT NULL UNIQUE,
                      description VARCHAR(512),
                      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      -- 软删除列。生产库由 ModelStore.ensureSchema 幂等补齐，
                      -- 测试这里直接建出来。
                      deleted_at TIMESTAMP NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE cairn_ontology_version (
                      id BIGINT AUTO_INCREMENT PRIMARY KEY,
                      ontology_id BIGINT NOT NULL,
                      version_no INT NOT NULL,
                      status VARCHAR(16) NOT NULL,
                      doc LONGTEXT NOT NULL,
                      rev INT NOT NULL DEFAULT 1,
                      created_by VARCHAR(128),
                      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_by VARCHAR(128),
                      updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      published_by VARCHAR(128),
                      published_at TIMESTAMP,
                      UNIQUE KEY uk_ov (ontology_id, version_no)
                    )
                    """);
        }
        store = new OntologyStore(conn);
    }

    @Nested
    @DisplayName("版本")
    class Versions {

        @Test
        @DisplayName("建本体后可以加草稿")
        void createDraft() throws Exception {
            long id = store.create("dept", "组织层级");
            var v = store.createDraft(id, VALID, "alice");

            assertThat(v.status()).isEqualTo(ModelVersion.Status.DRAFT);
            assertThat(v.versionNo()).isEqualTo(1);
        }

        @Test
        @DisplayName("已发布的版本不能改 —— 与模型规则一致")
        void publishedIsImmutable() throws Exception {
            long id = store.create("dept", null);
            var v = store.createDraft(id, VALID, "alice");
            store.publish(v.id(), "alice");

            assertThatThrownBy(() -> store.updateDraft(v.id(), VALID, 1, "alice"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不可变");
        }

        @Test
        @DisplayName("发布新版本时旧的转 ARCHIVED")
        void oldArchived() throws Exception {
            long id = store.create("dept", null);
            var v1 = store.createDraft(id, VALID, "a");
            store.publish(v1.id(), "a");
            var v2 = store.createDraft(id, VALID, "b");
            store.publish(v2.id(), "b");

            assertThat(store.versionById(v1.id()).orElseThrow().status())
                    .isEqualTo(ModelVersion.Status.ARCHIVED);
            assertThat(store.published(id).orElseThrow().id()).isEqualTo(v2.id());
        }

        @Test
        @DisplayName("乐观锁：rev 不匹配冲突")
        void optimisticLock() throws Exception {
            long id = store.create("dept", null);
            var v = store.createDraft(id, VALID, "alice");
            store.updateDraft(v.id(), VALID, v.rev(), "alice");

            assertThatThrownBy(() -> store.updateDraft(v.id(), VALID, v.rev(), "bob"))
                    .isInstanceOf(ModelStore.ConflictException.class);
        }
    }

    @Nested
    @DisplayName("校验：本体不能有环")
    class CycleValidation {

        @Test
        @DisplayName("存草稿时就拒绝带环的本体")
        void cycleRejectedOnCreate() throws Exception {
            long id = store.create("dept", null);

            assertThatThrownBy(() -> store.createDraft(id, """
                    name: cyclic
                    ontology:
                      - {concept: A, type: EntityType, extends: [B]}
                      - {concept: B, type: EntityType, extends: [A]}
                    """, "alice"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("环");
        }

        @Test
        @DisplayName("解析不了的本体拒绝")
        void invalidRejected() throws Exception {
            long id = store.create("dept", null);

            assertThatThrownBy(() -> store.createDraft(id, "not: a: valid", "alice"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("能加载的本体可以通过校验")
        void validPasses() {
            var o = OntologyStore.validate(VALID);
            assertThat(o.closureOf("Dept"))
                    .containsExactlyInAnyOrder("Dept", "TechDept", "RndDept");
        }

        @Test
        @DisplayName("extends 写成标量时，报错要说清「应该是数组」")
        void scalarExtendsExplained() {
            // 用户照着「A extends B」的直觉写 `extends: Dept`，
            // Jackson 抛的是 `Cannot construct instance of java.util.ArrayList`。
            // 那句话里没有「数组」二字，用户不知道该怎么改。
            assertThatThrownBy(() -> OntologyStore.validate("""
                    name: d
                    ontology:
                      - {concept: Dept, type: EntityType}
                      - {concept: TechDept, type: EntityType, extends: Dept}
                    """))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("数组")
                    .hasMessageContaining("extends");
        }

        @Test
        @DisplayName("报错里不出现 Java 类名")
        void noJavaClassNames() {
            assertThatThrownBy(() -> OntologyStore.validate("""
                    name: d
                    ontology:
                      - {concept: TechDept, type: EntityType, extends: Dept}
                    """))
                    .as("面向用户的报错不该让人去查 java.util.ArrayList 是什么")
                    .satisfies(e -> assertThat(e.getMessage())
                            .doesNotContain("java.util")
                            .doesNotContain("construct instance"));
        }
    }

    @Nested
    @DisplayName("数据库操作")
    class StorageDetails {

        @Test
        @DisplayName("本体名限 ASCII —— 它进 URL")
        void asciiName() throws Exception {
            assertThatThrownBy(() -> store.create("本体", null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("重名被拒绝")
        void duplicateName() throws Exception {
            store.create("dept", null);
            assertThatThrownBy(() -> store.create("dept", null))
                    .isInstanceOf(java.sql.SQLIntegrityConstraintViolationException.class);
        }

        @Test
        @DisplayName("没有草稿时 published 为空")
        void noPublishedInitially() throws Exception {
            long id = store.create("dept", null);
            store.createDraft(id, VALID, "a");

            assertThat(store.published(id)).isEmpty();
        }
    }

    @Nested
    @DisplayName("列表页统计")
    class Stats {

        @Test
        @DisplayName("未发布的本体概念数为 0 —— 草稿不算生效概念")
        void unpublishedHasZeroConcepts() throws Exception {
            long id = store.create("dept", null);
            store.createDraft(id, VALID, "a");

            var st = store.statsByOntologyId().get(id);

            assertThat(st.conceptCount())
                    .as("草稿没发布，概念还没生效")
                    .isZero();
            assertThat(st.draftCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("发布后概念数就是已发布版本里的数量")
        void publishedCountsConcepts() throws Exception {
            long id = store.create("dept", null);
            var v = store.createDraft(id, VALID, "a");
            store.publish(v.id(), "a");

            assertThat(store.statsByOntologyId().get(id).conceptCount())
                    .as("VALID 里有 Dept / TechDept / RndDept 三个概念")
                    .isEqualTo(3);
        }

        @Test
        @DisplayName("没有版本的本体也有条目 —— 不能返回 null")
        void noVersionsStillPresent() throws Exception {
            long id = store.create("bare", null);

            var st = store.statsByOntologyId().get(id);

            assertThat(st).isNotNull();
            assertThat(st.versionCount()).isZero();
            assertThat(st.conceptCount()).isZero();
        }
    }

    @Nested
    @DisplayName("latestPublished —— 生效本体的选择规则")
    class LatestPublished {

        /** 建本体 + 一个草稿，返回 (本体 id, 草稿版本 id)。 */
        private long[] draft(String name) throws Exception {
            long id = store.create(name, null);
            var v = store.createDraft(id, VALID, "a");
            return new long[]{id, v.id()};
        }

        @Test
        @DisplayName("取最近发布的那个，不是名字排序第一个")
        void picksMostRecent() throws Exception {
            // 名字故意让字母序与发布顺序相反：alpha 先发，beta 后发。
            // 旧实现取 list() 第一个（字母序）= alpha，与「发布即生效」不一致。
            long[] alpha = draft("alpha");
            long[] beta = draft("beta");
            store.publish(alpha[1], "a");
            // published_at 精度到秒，隔开以免同秒
            Thread.sleep(1100);
            store.publish(beta[1], "a");

            assertThat(store.latestPublished()).get()
                    .extracting(OntologyStore.OntologySummary::name)
                    .isEqualTo("beta");
        }

        @Test
        @DisplayName("发布顺序反过来时，结论也跟着反过来 —— 不是写死按名字")
        void orderMatters() throws Exception {
            long[] alpha = draft("alpha");
            long[] beta = draft("beta");
            store.publish(beta[1], "a");
            Thread.sleep(1100);
            store.publish(alpha[1], "a");

            assertThat(store.latestPublished()).get()
                    .extracting(OntologyStore.OntologySummary::name)
                    .isEqualTo("alpha");
        }

        @Test
        @DisplayName("没有已发布本体时为空")
        void emptyWhenNonePublished() throws Exception {
            draft("only-draft");

            assertThat(store.latestPublished()).isEmpty();
        }
    }
}
