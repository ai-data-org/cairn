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
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 指标责任人的测试。重点在两条契约：
 *
 * <ol>
 *   <li><b>对账</b>：指标被删掉后，责任人必须变成可见的孤儿，而不是静默消失</li>
 *   <li><b>乐观锁</b>：两人同时改一条，后改的拿到冲突而不是覆盖</li>
 * </ol>
 */
@DisplayName("指标责任人")
class MetricOwnerStoreTest {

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

    private Connection conn;
    private MetricOwnerStore owners;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection(
                "jdbc:h2:mem:owner" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL",
                "sa", "");
        new ModelStore(conn).ensureSchema();
        owners = new MetricOwnerStore(conn);
    }

    @AfterEach
    void tearDown() throws Exception {
        conn.close();
    }

    private static SemanticModel model() {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    @DisplayName("保存")
    class Saving {

        @Test
        @DisplayName("第一次保存是插入，rev 从 1 开始")
        void insert() throws Exception {
            var e = owners.save("retail", "revenue", "alice", "bob",
                    "每日 08:00 前", 90, null, null, "ops");

            assertThat(e.rev()).isEqualTo(1);
            assertThat(e.owner()).isEqualTo("alice");
            assertThat(e.backup()).isEqualTo("bob");
            assertThat(e.reviewDays()).isEqualTo(90);
        }

        @Test
        @DisplayName("带对的 rev 更新成功，rev 递增")
        void updateWithCorrectRev() throws Exception {
            owners.save("retail", "revenue", "alice", null, null, null, null, null, "ops");
            var e = owners.save("retail", "revenue", "carol", null, null, null, null, 1, "ops2");

            assertThat(e.owner()).isEqualTo("carol");
            assertThat(e.rev()).isEqualTo(2);
        }

        @Test
        @DisplayName("rev 不对时冲突，不覆盖别人刚做的修改")
        void updateWithStaleRevConflicts() throws Exception {
            owners.save("retail", "revenue", "alice", null, null, null, null, null, "ops");
            // 第二个人基于 rev=1 的副本在改，但第一个人已经改过了
            owners.save("retail", "revenue", "bob", null, null, null, null, 1, "ops2");

            assertThatThrownBy(() ->
                    owners.save("retail", "revenue", "eve", null, null, null, null, 1, "ops3"))
                    .isInstanceOf(ModelStore.ConflictException.class);

            // 冲突后库里的值仍是 bob 那版，没被覆盖
            assertThat(owners.find("retail", "revenue").orElseThrow().owner())
                    .isEqualTo("bob");
        }

        @Test
        @DisplayName("一个字段都没填时拒绝 —— 空记录会让「责任人 N/M」虚高")
        void rejectsAllBlank() {
            // 「有记录」与「有人负责」必须同一件事。允许写一条全空的记录，
            // 会让覆盖率这个数不再可信：点开看写着「未指派」，
            // 但统计里算它一个。
            assertThatThrownBy(() ->
                    owners.save("retail", "revenue", null, null, null, null, null, null, "x"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("至少填一项");
            assertThatThrownBy(() ->
                    owners.save("retail", "revenue", "  ", "", null, null, "\t", null, "x"))
                    .as("空白字符串等同于没填")
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("只填复核周期也算填了 —— 不是只有责任人算数")
        void reviewDaysAloneIsEnough() throws Exception {
            var e = owners.save("retail", "revenue", null, null, null, 30, null, null, "x");
            assertThat(e.reviewDays()).isEqualTo(30);
        }

        @Test
        @DisplayName("复核周期不能是负数")
        void negativeReviewDaysRejected() {
            assertThatThrownBy(() ->
                    owners.save("retail", "revenue", "a", null, null, -1, null, null, "x"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("负数");
        }
    }

    @Nested
    @DisplayName("对账")
    class Reconciling {

        @Test
        @DisplayName("指标还在 → 正常；指标删了 → 进孤儿")
        void orphansAreVisible() throws Exception {
            owners.save("retail", "revenue", "alice", null, null, null, null, null, "ops");
            owners.save("retail", "gone_metric", "bob", null, null, null, null, null, "ops");

            var review = owners.reconcile(Map.of("retail", model()));

            assertThat(review.entries())
                    .extracting(MetricOwnerStore.Entry::metricName)
                    .containsExactly("revenue");
            assertThat(review.orphans())
                    .as("挂在已删指标上的责任人必须单独列出来 —— 否则会以为那个数还有人在盯")
                    .extracting(MetricOwnerStore.Entry::metricName)
                    .containsExactly("gone_metric");
        }

        @Test
        @DisplayName("模型本身没了，它的责任人也是孤儿")
        void modelGoneMeansOrphans() throws Exception {
            owners.save("retail", "revenue", "alice", null, null, null, null, null, "ops");

            var review = owners.reconcile(Map.of());  // 没有任何已发布模型

            assertThat(review.entries()).isEmpty();
            assertThat(review.orphans()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("复核到期")
    class ReviewDue {

        @Test
        @DisplayName("没设周期 = 永不到期")
        void noCycleNeverOverdue() throws Exception {
            var e = owners.save("retail", "revenue", "a", null, null, null, null, null, "x");
            assertThat(e.reviewOverdue(Instant.now().plusSeconds(86400L * 3650)))
                    .isFalse();
        }

        @Test
        @DisplayName("周期到了就报到期")
        void overdueAfterCycle() throws Exception {
            var e = owners.save("retail", "revenue", "a", null, null, 30, null, null, "x");
            // updatedAt 是刚写的，所以 31 天后算到期
            assertThat(e.reviewOverdue(Instant.now().plusSeconds(86400L * 31)))
                    .isTrue();
            // 而在周期内不算
            assertThat(e.reviewOverdue(Instant.now().plusSeconds(86400L * 10)))
                    .isFalse();
        }
    }

    @Test
    @DisplayName("删除一条")
    void delete() throws Exception {
        owners.save("retail", "revenue", "a", null, null, null, null, null, "x");

        assertThat(owners.delete("retail", "revenue")).isTrue();
        assertThat(owners.find("retail", "revenue")).isEmpty();
        assertThat(owners.delete("retail", "revenue"))
                .as("再删一次返回 false，而不是报错")
                .isFalse();
    }
}
