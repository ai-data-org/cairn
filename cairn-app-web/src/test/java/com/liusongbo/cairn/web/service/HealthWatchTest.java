package com.liusongbo.cairn.web.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 体检通知的测试：**为什么这条该播、那条不该播**。
 *
 * <p>这一组是 M8 里最容易做错的部分。做错了表现为「通知太多」，
 * 而通知太多的后果是用户关掉通知 —— 于是真正该看的那条也一起没了。
 * 所以这里逐条钉死「播 / 不播」的判断。
 */
@DisplayName("体检通知")
class HealthWatchTest {

    private static HealthWatch.Snapshot snap(String model, int score, int blocking,
                                             String... failing) {
        Set<String> ids = new LinkedHashSet<>(java.util.List.of(failing));
        return new HealthWatch.Snapshot(model, score, blocking, ids.size(), ids);
    }

    /** 只关心分数与能否用的假 Health —— usable 由 blocking 决定。 */
    private static com.liusongbo.cairn.spec.tool.ModelHealth.Health health(int score, int blocking) {
        return new com.liusongbo.cairn.spec.tool.ModelHealth.Health(
                score, java.util.List.of(), blocking, 0);
    }

    private static HealthWatch.Notification compare(HealthWatch.Snapshot prev,
                                                    HealthWatch.Snapshot now) {
        return HealthWatch.compare(now.model(), prev, now, health(now.score(), now.blocking()));
    }

    @Nested
    @DisplayName("该播的")
    class ShouldNotify {

        @Test
        @DisplayName("首次体检报一次基线")
        void baseline() {
            var n = compare(null, snap("m", 100, 0));

            assertThat(n).isNotNull();
            assertThat(n.kind()).isEqualTo(HealthWatch.Kind.BASELINE);
            assertThat(n.previous()).as("没有上次").isEqualTo(-1);
        }

        @Test
        @DisplayName("从可用变成不可用 —— 最要紧的一类")
        void becameUnusable() {
            var n = compare(snap("m", 95, 0), snap("m", 55, 1, "cardinality"));

            assertThat(n.kind()).isEqualTo(HealthWatch.Kind.BECAME_UNUSABLE);
            assertThat(n.message()).contains("不可用");
            assertThat(n.addedFailing()).containsExactly("cardinality");
        }

        @Test
        @DisplayName("从不可用恢复可用")
        void becameUsable() {
            var n = compare(snap("m", 55, 1, "cardinality"), snap("m", 95, 0));

            assertThat(n.kind()).isEqualTo(HealthWatch.Kind.BECAME_USABLE);
            assertThat(n.fixedFailing()).containsExactly("cardinality");
        }

        @Test
        @DisplayName("跨档位下降：88 → 62")
        void bandDrop() {
            // 88 在 WATCH 档（70–89），62 在 BAD 档（<70）。
            // 两者都能用（blocking=0），但积累已经到了另一个人该看的地步。
            var n = compare(snap("m", 88, 0), snap("m", 62, 0, "dataset_description"));

            assertThat(n).isNotNull();
            assertThat(n.kind()).isEqualTo(HealthWatch.Kind.REGRESSED);
        }

        @Test
        @DisplayName("同档位但新增了具体问题 —— 播，因为那是可行动的")
        void sameBandNewProblem() {
            // 92 与 87 都在 GOOD 档（>=90 / 70–89）… 这里刻意用同档的例子：
            // 82 → 79，失败集合从 {dataset_description} 变成
            // {dataset_description, metric_description}
            var n = compare(snap("m", 82, 0, "dataset_description"),
                    snap("m", 79, 0, "dataset_description", "metric_description"));

            assertThat(n).isNotNull();
            assertThat(n.addedFailing()).containsExactly("metric_description");
        }
    }

    @Nested
    @DisplayName("不该播的")
    class ShouldStayQuiet {

        @Test
        @DisplayName("结论完全没变")
        void unchanged() {
            var n = compare(snap("m", 100, 0), snap("m", 100, 0));
            assertThat(n).isNull();
        }

        @Test
        @DisplayName("同档位内的微小改善 —— 不播")
        void smallImprovementWithinBand() {
            // 75 → 78 都在 WATCH 档。全播的话，一个团队花两周
            // 把 72 修到 88，会收到十几条通知。
            var n = compare(
                    snap("m", 75, 0, "dataset_description"),
                    snap("m", 78, 0));
            assertThat(n).isNull();
        }

        @Test
        @DisplayName("分数掉了几分但还在同一档、且问题集合没变 —— 不播")
        void smallDropWithinBand() {
            var n = compare(
                    snap("m", 82, 0, "dataset_description"),
                    snap("m", 80, 0, "dataset_description"));
            assertThat(n).isNull();
        }
    }

    @Test
    @DisplayName("档位边界：90 是 GOOD，89 是 WATCH，70 是 WATCH，69 是 BAD")
    void bandBoundaries() {
        assertThat(HealthWatch.Band.of(100)).isEqualTo(HealthWatch.Band.GOOD);
        assertThat(HealthWatch.Band.of(90)).isEqualTo(HealthWatch.Band.GOOD);
        assertThat(HealthWatch.Band.of(89)).isEqualTo(HealthWatch.Band.WATCH);
        assertThat(HealthWatch.Band.of(70)).isEqualTo(HealthWatch.Band.WATCH);
        assertThat(HealthWatch.Band.of(69)).isEqualTo(HealthWatch.Band.BAD);
    }
}
