package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型存储的测试。
 *
 * <p>核心承诺（ADR-0010）：
 * <ul>
 *   <li>版本不可变 —— 已发布的不能改</li>
 *   <li>乐观锁 —— 并发编辑时后提交的失败</li>
 *   <li>草稿不出现在 {@code /query} 的路径上</li>
 *   <li>发布前校验 —— 存不进去的东西不能发布</li>
 * </ul>
 */
@DisplayName("模型存储")
class ModelStoreTest {

    private Connection conn;
    private ModelStore store;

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

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection(
                "jdbc:h2:mem:store" + System.nanoTime()
                        + ";DB_CLOSE_DELAY=-1;MODE=MySQL", "sa", "");
        store = new ModelStore(conn);
        store.ensureSchema();
    }

    @Nested
    @DisplayName("初始状态")
    class Initial {

        @Test
        @DisplayName("建表后有 default 模型和一个草稿 —— 用户不必从零开始")
        void seedsDefaultModel() throws Exception {
            var models = store.listModels();

            assertThat(models).extracting(ModelStore.ModelSummary::name).contains("default");
            var def = store.findModelByName("default").orElseThrow();
            assertThat(store.listVersions(def.id()))
                    .as("给一个可编辑的起点，否则第一步是空的")
                    .hasSize(1);
        }

        @Test
        @DisplayName("初始没有已发布版本 —— 不能查询")
        void nothingPublishedInitially() throws Exception {
            var def = store.findModelByName("default").orElseThrow();

            assertThat(store.published(def.id())).isEmpty();
        }
    }

    @Nested
    @DisplayName("版本不可变")
    class Immutability {

        @Test
        @DisplayName("已发布的版本不能修改")
        void publishedVersionCannotBeUpdated() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            var draft = store.createDraft(modelId, VALID_MODEL, "alice");
            store.publish(draft.id(), "alice", "首次发布");

            assertThatThrownBy(() -> store.updateDraft(draft.id(), VALID_MODEL, 1, "alice"))
                    .as("已发布的版本改了就破坏「查询用的配置不变」这个前提")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不可变");
        }

        @Test
        @DisplayName("发布新版本时旧的转 ARCHIVED，不删除")
        void oldVersionArchivedNotDeleted() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            var v1 = store.createDraft(modelId, VALID_MODEL, "alice");
            store.publish(v1.id(), "alice", null);

            var v2 = store.createDraft(modelId, VALID_MODEL, "bob");
            store.publish(v2.id(), "bob", null);

            var versions = store.listVersions(modelId);
            assertThat(versions.stream().filter(v -> v.id() == v1.id()).findFirst()
                    .orElseThrow().status())
                    .as("追溯时要能找回旧版本，所以归档不删除")
                    .isEqualTo(ModelVersion.Status.ARCHIVED);
            assertThat(store.published(modelId).orElseThrow().id()).isEqualTo(v2.id());
        }

        @Test
        @DisplayName("同时只有一个 PUBLISHED")
        void onlyOnePublished() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            store.publish(store.createDraft(modelId, VALID_MODEL, "a").id(), "a", null);
            store.publish(store.createDraft(modelId, VALID_MODEL, "b").id(), "b", null);

            long publishedCount = store.listVersions(modelId).stream()
                    .filter(ModelVersion::isPublished).count();
            assertThat(publishedCount).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("乐观锁")
    class OptimisticLock {

        @Test
        @DisplayName("rev 不匹配时冲突")
        void staleRevConflicts() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            var v = store.createDraft(modelId, VALID_MODEL, "alice");

            // alice 先改成功
            store.updateDraft(v.id(), VALID_MODEL, v.rev(), "alice");

            // bob 拿着旧的 rev 来改
            assertThatThrownBy(() -> store.updateDraft(v.id(), VALID_MODEL, v.rev(), "bob"))
                    .isInstanceOf(ModelStore.ConflictException.class)
                    .hasMessageContaining("已被他人修改");
        }

        @Test
        @DisplayName("成功修改后 rev 递增")
        void revIncrements() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            var v = store.createDraft(modelId, VALID_MODEL, "alice");

            var updated = store.updateDraft(v.id(), VALID_MODEL, v.rev(), "alice");

            assertThat(updated.rev()).isEqualTo(v.rev() + 1);
        }
    }

    @Nested
    @DisplayName("校验")
    class Validation {

        @Test
        @DisplayName("存不进去的文档在创建草稿时就拒绝")
        void invalidDocRejectedOnCreate() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();

            assertThatThrownBy(() -> store.createDraft(modelId, "not: a: valid: model", "a"))
                    .as("存一个加载不了的东西进去，用户下次打开才发现它坏了")
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("更新时同样校验")
        void invalidDocRejectedOnUpdate() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            var v = store.createDraft(modelId, VALID_MODEL, "alice");

            assertThatThrownBy(() -> store.updateDraft(v.id(), "{\"broken\": true}", v.rev(), "a"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("发布的供给方")
    class Provider {

        @Test
        @DisplayName("没有发布版本时 provider 返回空 —— 不回落到草稿")
        void noPublishedMeansEmpty() throws Exception {
            var provider = new StoreBackedProvider(store);

            assertThat(provider.current("default"))
                    .as("草稿不该影响生产查询（ADR-0010）")
                    .isEmpty();
        }

        @Test
        @DisplayName("发布后 provider 能取到")
        void afterPublishProviderSeesIt() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            var v = store.createDraft(modelId, VALID_MODEL, "alice");
            store.publish(v.id(), "alice", null);

            var provider = new StoreBackedProvider(store);
            assertThat(provider.current("default")).isPresent();
        }

        @Test
        @DisplayName("同一版本重复取只解析一次 —— 缓存起作用")
        void parsedOncePerVersion() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            store.publish(store.createDraft(modelId, VALID_MODEL, "a").id(), "a", null);

            var provider = new StoreBackedProvider(store);
            for (int i = 0; i < 10; i++) {
                provider.current("default");
            }

            assertThat(provider.parseCount())
                    .as("10 次请求只该解析 1 次")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("发布新版本后缓存自然失效 —— 不需要广播")
        void newVersionInvalidatesByKey() throws Exception {
            long modelId = store.findModelByName("default").orElseThrow().id();
            store.publish(store.createDraft(modelId, VALID_MODEL, "a").id(), "a", null);
            var provider = new StoreBackedProvider(store);
            provider.current("default");

            store.publish(store.createDraft(modelId, VALID_MODEL, "b").id(), "b", null);
            provider.current("default");

            assertThat(provider.parseCount())
                    .as("新版本对应新的 versionId，缓存键不同 → 重新解析一次")
                    .isEqualTo(2);
        }

        @Test
        @DisplayName("不存在的模型返回空，不抛异常")
        void unknownModelIsEmpty() throws Exception {
            var provider = new StoreBackedProvider(store);
            assertThat(provider.current("no_such_model")).isEmpty();
        }
    }

    @Nested
    @DisplayName("模型名约束")
    class Naming {

        @Test
        @DisplayName("模型名会进 URL，限死 ASCII")
        void asciiOnly() throws Exception {
            assertThatThrownBy(() -> store.createModel("模型", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("字母开头");
            assertThatThrownBy(() -> store.createModel("has space", null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.createModel("1starts_with_digit", null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("合法名字可以建")
        void validName() throws Exception {
            long id = store.createModel("sales_v2", "销售模型");
            assertThat(id).isPositive();
        }
    }

    @Nested
    @DisplayName("列表页统计")
    class Stats {

        @Test
        @DisplayName("没有版本的模型统计为全零，而不是缺席")
        void modelWithoutVersionsHasZeroStats() throws Exception {
            long id = store.createModel("bare", null);

            var st = store.statsByModelId().get(id);

            // **不能返回 null**：列表页拿不到就会渲染成 undefined / NaN。
            // 用例断言「有值且为零」，因为「0 个版本」是一个真实状态。
            assertThat(st).isNotNull();
            assertThat(st.versionCount()).isZero();
            assertThat(st.draftCount()).isZero();
            assertThat(st.lastPublishedAt()).isNull();
        }

        @Test
        @DisplayName("计数草稿与已发布")
        void countsDraftsAndPublished() throws Exception {
            long id = store.createModel("m1", null);
            var v1 = store.createDraft(id, VALID_MODEL.replace("name: m", "name: m1"), "a");
            store.publish(v1.id(), "a", "首版");
            store.createDraft(id, VALID_MODEL.replace("name: m", "name: m1"), "a");

            var st = store.statsByModelId().get(id);

            assertThat(st.versionCount()).isEqualTo(2);
            assertThat(st.draftCount())
                    .as("有一个草稿还没发布 —— 列表页据此标「待发布」")
                    .isEqualTo(1);
            assertThat(st.lastPublishedAt()).isNotNull();
        }

        @Test
        @DisplayName("一次查询覆盖所有模型，不做 N+1")
        void coversAllModels() throws Exception {
            long a = store.createModel("aaa", null);
            long b = store.createModel("bbb", null);
            store.createDraft(a, VALID_MODEL.replace("name: m", "name: aaa"), "x");
            store.createDraft(b, VALID_MODEL.replace("name: m", "name: bbb"), "y");

            var all = store.statsByModelId();

            assertThat(all).containsKeys(a, b);
        }

        @Test
        @DisplayName("最后改动人取时间最新那条，不是字典序最大的人名")
        void lastUpdatedByIsLatest() throws Exception {
            long id = store.createModel("m2", null);
            var v = store.createDraft(id, VALID_MODEL.replace("name: m", "name: m2"), "zed");
            // 换成 alphabetically 更小的人来改，若用 MAX(updated_by) 会拿到 zed
            store.updateDraft(v.id(), VALID_MODEL.replace("name: m", "name: m2"),
                    v.rev(), "alice");

            var st = store.statsByModelId().get(id);

            assertThat(st.lastUpdatedBy()).isEqualTo("alice");
        }
    }
}
