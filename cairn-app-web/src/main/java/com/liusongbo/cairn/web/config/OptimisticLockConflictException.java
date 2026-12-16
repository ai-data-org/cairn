package com.liusongbo.cairn.web.config;

/**
 * 乐观锁冲突（模型版本、本体版本、策略、数据源、指标责任人共用）。
 *
 * <p>统一异常类型让前端只需处理一条 409 conflict 分支：
 * {@code details.expectedRev} / {@code details.actualRev}。
 */
public class OptimisticLockConflictException extends RuntimeException {

    private final int expected;
    private final int actual;

    public OptimisticLockConflictException(String message, int expected, int actual) {
        super(message);
        this.expected = expected;
        this.actual = actual;
    }

    /** 模型/本体版本冲突（{"期望 rev=X，实际 rev=Y"}）。 */
    public static OptimisticLockConflictException version(long versionId, int expected, int actual) {
        return new OptimisticLockConflictException(
                "版本已被他人修改（期望 rev=" + expected + "，实际 rev=" + actual
                        + "）。请刷新后重试。",
                expected, actual);
    }

    public int expected() {
        return expected;
    }

    public int actual() {
        return actual;
    }
}
