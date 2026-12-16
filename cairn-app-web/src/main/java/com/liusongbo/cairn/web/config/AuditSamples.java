package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.web.entity.CairnAudit;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 从审计表取回放样本（ADR-0011）。走 MyBatis-Plus：
 * 按时间窗取回有指标的行，在内存里按「指标 + 维度 + outcome」聚合计数。
 */
public class AuditSamples {

    private static final Logger log = LoggerFactory.getLogger(AuditSamples.class);

    private final CairnAuditMapper mapper;

    public AuditSamples(CairnAuditMapper mapper) {
        this.mapper = mapper;
    }

    public boolean configured() {
        return mapper != null;
    }

    /**
     * 取最近的查询样本，按形状去重（同形状带出现次数），再按次数降序截断。
     * 审计表不存在或为空时返回空列表，不抛异常。
     */
    public List<ImpactAnalysis.Sample> recent(int days, int limit) {
        if (mapper == null) {
            return List.of();
        }
        Instant since = Instant.now().minus(Duration.ofDays(Math.abs(days)));
        List<CairnAudit> rows;
        try {
            rows = mapper.selectList(new LambdaQueryWrapper<CairnAudit>()
                    .select(CairnAudit::getMetrics,
                            CairnAudit::getGroupBy,
                            CairnAudit::getOutcome)
                    .ge(CairnAudit::getAtTime, since)
                    .isNotNull(CairnAudit::getMetrics));
        } catch (RuntimeException e) {
            if (isMissingTable(e)) {
                log.info("审计表不存在，影响面不可用：{}", e.getMessage());
                return List.of();
            }
            throw e;
        }
        record Shape(String metrics, String groupBy, String outcome) {
        }
        Map<Shape, Integer> counts = new LinkedHashMap<>();
        for (CairnAudit r : rows) {
            Shape s = new Shape(r.getMetrics(), r.getGroupBy(), r.getOutcome());
            counts.merge(s, 1, Integer::sum);
        }
        List<Map.Entry<Shape, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort(Comparator.comparingInt((Map.Entry<Shape, Integer> e) -> e.getValue())
                .reversed());
        List<ImpactAnalysis.Sample> out = new ArrayList<>();
        for (var e : sorted) {
            if (out.size() >= limit) {
                break;
            }
            Shape s = e.getKey();
            out.add(new ImpactAnalysis.Sample(
                    split(s.metrics()), split(s.groupBy()), s.outcome(), e.getValue()));
        }
        log.debug("取审计样本：since={} limit={} → {} 条", since, limit, out.size());
        return out;
    }

    /**
     * 是不是「审计表不存在」。判断必须窄：只认表缺失，不认列缺失，
     * 否则真实错误会被静默当成「没有历史查询」。
     */
    private static boolean isMissingTable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg == null) {
                continue;
            }
            String m = msg.toLowerCase(Locale.ROOT);
            if (m.contains("unknown column") || m.contains("no such column")) {
                return false;
            }
            if (m.contains("table") && (m.contains("doesn't exist")
                    || m.contains("does not exist") || m.contains("unknown table"))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
