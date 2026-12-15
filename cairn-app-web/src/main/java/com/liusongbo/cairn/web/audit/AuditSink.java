package com.liusongbo.cairn.web.audit;

/**
 * 审计写入器。**同步写** —— 见 ADR-0009。
 *
 * <h2>写失败不能阻断查询</h2>
 *
 * <p>{@link #record} 不允许抛异常。实现方必须自己吞掉写入失败并记一条
 * 本地日志 —— 因为审计意义是事后追溯，如果它成了可用性瓶颈，
 * 运维第一件事就是把它关掉，那就什么都没有了。
 *
 * <p>这不是「可以随便失败」的意思：失败要在日志里明确报警，
 * 让运维知道「这段时间的审计有洞」。
 */
public interface AuditSink {

    /**
     * 写一条。**必须自己处理失败，不抛异常。**
     *
     * <p>理由见接口注释：审计写失败不该让一次正常的查询返回 500。
     */
    void record(AuditRecord record);

    /** 不审计。用于测试与「明确不要审计」的部署。 */
    static AuditSink noop() {
        return r -> {
        };
    }

    /**
     * 写到日志。没有审计表时的兜底 —— 它不会丢（日志会被收集），
     * 但不能查询、不能统计。
     *
     * <p>作为默认实现而不是唯一实现：真正的审计需要能查，
     * 而「翻日志 grep」不是能查。
     *
     * <p>方法名保持 {@code stderr} 是历史原因（它原来打 System.err）。
     * 现在走 slf4j，输出通道由 logback 配置决定。
     */
    static AuditSink stderr() {
        org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger("cairn.audit");
        return r -> {
            StringBuilder sb = new StringBuilder("[AUDIT] ");
            sb.append(r.at()).append(' ');
            sb.append(r.outcome()).append(' ');
            sb.append("user=").append(r.userId());
            if (!r.roles().isEmpty()) {
                sb.append(" roles=").append(r.roles());
            }
            sb.append(" trace=").append(r.traceId());
            if (r.query() != null) {
                sb.append(" metrics=").append(r.query().metrics());
                if (!r.query().groupBy().isEmpty()) {
                    sb.append(" by=").append(r.query().groupBy());
                }
            }
            if (r.reason() != null) {
                sb.append(" reason=").append(r.reason());
            }
            if (r.rowCount() != null) {
                sb.append(" rows=").append(r.rowCount());
            }
            if (r.truncated()) {
                sb.append(" truncated=true");
            }
            sb.append(" elapsedMs=").append(r.elapsedMs());
            if (r.error() != null) {
                sb.append(" error=").append(r.error());
            }
            log.info(sb.toString());
        };
    }
}
