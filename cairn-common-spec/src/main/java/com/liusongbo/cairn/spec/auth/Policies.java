package com.liusongbo.cairn.spec.auth;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.Set;

/**
 * 内置策略。
 *
 * <h2>默认是 {@link #denyAll()}，不是 {@link #open()}</h2>
 *
 * <p>见 ADR-0007：漏配策略的后果，两种默认值完全不同 ——
 * 全拒是可见的报错，全放是不可见的越权。
 *
 * <p>{@link #open()} 只为本地开发与测试存在，名字上就说明它是放开的。
 */
public final class Policies {

    private Policies() {
    }

    /**
     * 全拒。**默认策略** —— 忘了配置时用它。
     *
     * <p>它让每个查询都返回 {@code FORBIDDEN}，用户会来问「为什么查不了」，
     * 而不是安静地看到不该看的数据。
     */
    public static AccessPolicy denyAll() {
        return new AccessPolicy() {
            @Override
            public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
                return Verdict.DENY;
            }

            @Override
            public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                return Verdict.DENY;
            }

            @Override
            public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                return new RowScope.Denied();
            }
        };
    }

    /**
     * 全放行。**仅用于本地开发与测试。**
     *
     * <p>命名是 {@code open} 而不是 {@code allowAll} —— 前者一听就知道
     * 是「门开着」，后者容易让人误以为这是正常的权限模型。
     *
     * <p>生产环境用它会越权。没有编译期保护（那需要运行期配置校验），
     * 所以靠命名与文档提醒。
     */
    public static AccessPolicy open() {
        return new AccessPolicy() {
            @Override
            public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
                return Verdict.ALLOW;
            }

            @Override
            public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                return Verdict.ALLOW;
            }

            @Override
            public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                return new RowScope.Unrestricted();
            }

            @Override
            public Set<String> maskedFields(Principal p, SemanticModel m, Dataset d) {
                return Set.of();
            }
        };
    }
}
