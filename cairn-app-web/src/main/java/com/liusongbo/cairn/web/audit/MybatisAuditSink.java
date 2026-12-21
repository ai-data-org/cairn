package com.liusongbo.cairn.web.audit;

import com.liusongbo.cairn.web.entity.CairnAudit;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 写到数据库表的审计（MyBatis-Plus 版，替代原手写 JDBC 的审计写入器）。
 *
 * <p>审计表 {@code cairn_audit} 与配置表同库（ADR-0035）。每条记录通过
 * {@link CairnAuditMapper} 写入；写失败不能阻断查询，{@link #record} 吞掉异常并记日志。
 */
public final class MybatisAuditSink implements AuditSink {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(MybatisAuditSink.class);

    private final CairnAuditMapper mapper;
    private final Set<String> sensitiveFields;
    private final int maxSqlLength;
    private final int maxParamLength;

    public MybatisAuditSink(CairnAuditMapper mapper, Set<String> sensitiveFields) {
        this(mapper, sensitiveFields, 8000, 2000);
    }

    public MybatisAuditSink(CairnAuditMapper mapper, Set<String> sensitiveFields,
                            int maxSqlLength, int maxParamLength) {
        if (mapper == null) {
            throw new IllegalArgumentException("审计 Mapper 不能为空");
        }
        this.mapper = mapper;
        this.sensitiveFields = sensitiveFields == null ? Set.of() : Set.copyOf(sensitiveFields);
        this.maxSqlLength = maxSqlLength;
        this.maxParamLength = maxParamLength;
    }

    /**
     * 写一条，失败时抛运行时异常（供测试与启动期使用）。
     * 接口要求的 {@link #record} 是吞异常的版本。
     */
    public void recordOrThrow(AuditRecord r) {
        CairnAudit row = new CairnAudit();
        row.setTraceId(r.traceId());
        row.setAtTime(r.at());
        row.setUserId(r.userId());
        row.setRoles(join(r.roles()));
        row.setOutcome(r.outcome().name());
        row.setReason(r.reason());
        AuditRecord.QueryIntent q = r.query();
        if (q != null) {
            row.setMetrics(join(q.metrics()));
            row.setGroupBy(join(q.groupBy()));
            row.setFilterFields(join(q.filterFields()));
            row.setGrain(q.grain());
        }
        row.setSqlText(truncate(r.sql(), maxSqlLength));
        row.setParams(truncate(formatParams(r), maxParamLength));
        if (r.rowCount() == null) {
            row.setRowCount(null);
            row.setTruncated(null);
        } else {
            row.setRowCount(r.rowCount());
            row.setTruncated(r.truncated());
        }
        row.setElapsedMs(r.elapsedMs());
        row.setErrorMsg(truncate(r.error(), 512));
        mapper.insert(row);
    }

    /**
     * 接口要求的方法：吞掉所有异常并记日志。
     * 审计写失败不该让查询返回 500，但失败要报警。
     */
    @Override
    public void record(AuditRecord r) {
        try {
            recordOrThrow(r);
        } catch (RuntimeException e) {
            log.error("审计写入失败 trace={} user={}：{} —— 这一条审计丢失，"
                    + "请检查审计库可用性", r.traceId(), r.userId(), e.getMessage());
        }
    }

    /**
     * 格式化参数并脱敏：字段名命中 sensitiveFields → ***。按字段名不按值；
     * 字段名不可靠时（参数比字段多）保守脱敏。
     */
    private String formatParams(AuditRecord r) {
        List<Object> params = r.params();
        if (params.isEmpty()) {
            return null;
        }
        List<String> fields = r.query() == null ? List.of() : r.query().filterFields();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            String field = i < fields.size() ? fields.get(i) : null;
            boolean sensitive = field == null || hitSensitive(field);
            sb.append(sensitive ? "***" : String.valueOf(params.get(i)));
        }
        return sb.toString();
    }

    private boolean hitSensitive(String field) {
        String f = field.toLowerCase(Locale.ROOT);
        int dot = f.lastIndexOf('.');
        String bare = dot >= 0 ? f.substring(dot + 1) : f;
        for (String s : sensitiveFields) {
            String lower = s.toLowerCase(Locale.ROOT);
            if (f.equals(lower) || bare.equals(lower)) {
                return true;
            }
        }
        return false;
    }

    private static String join(java.util.Collection<String> c) {
        return c == null || c.isEmpty() ? null : String.join(",", c);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…[截断]";
    }
}
