package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.entity.CairnMetricOwner;
import com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 指标治理元数据的 MyBatis-Plus 持久化（替代原 {@code MetricOwnerStore}）。
 * 挂在「模型名 + 指标名」上；对账时把挂在已不存在指标上的记录列为孤儿。
 */
public class CairnMetricOwnerRepository {

    private final CairnMetricOwnerMapper mapper;

    public CairnMetricOwnerRepository(CairnMetricOwnerMapper mapper) {
        this.mapper = mapper;
    }

    /** 对账结果：当前模型里真实存在的指标责任人 + 孤儿。 */
    public record Review(List<CairnMetricOwner> entries, List<CairnMetricOwner> orphans) {
        public Review {
            entries = entries == null ? List.of() : List.copyOf(entries);
            orphans = orphans == null ? List.of() : List.copyOf(orphans);
        }
    }

    /** 列出全部责任人记录。按 model_name, metric_name 排序。 */
    public List<CairnMetricOwner> list() {
        return mapper.selectList(new LambdaQueryWrapper<CairnMetricOwner>()
                .orderByAsc(CairnMetricOwner::getModelName)
                .orderByAsc(CairnMetricOwner::getMetricName));
    }

    /** 与一组已发布模型对账。 */
    public Review reconcile(Map<String, SemanticModel> published) {
        List<CairnMetricOwner> entries = new ArrayList<>();
        List<CairnMetricOwner> orphans = new ArrayList<>();
        for (CairnMetricOwner e : list()) {
            SemanticModel m = published.get(e.getModelName());
            if (m != null && m.metric(e.getMetricName()).isPresent()) {
                entries.add(e);
            } else {
                orphans.add(e);
            }
        }
        return new Review(entries, orphans);
    }

    public Optional<CairnMetricOwner> find(String modelName, String metricName) {
        return Optional.ofNullable(mapper.selectOne(new LambdaQueryWrapper<CairnMetricOwner>()
                .eq(CairnMetricOwner::getModelName, modelName)
                .eq(CairnMetricOwner::getMetricName, metricName)));
    }

    /**
     * 保存一条。不存在则插入（rev 1），存在则按 expectedRev 乐观锁更新。
     *
     * @param expectedRev 更新时必填；插入时忽略
     * @throws OptimisticLockConflictException 有人先改了
     */
    @Transactional
    public CairnMetricOwner save(String modelName, String metricName, String owner, String backup,
                                 String sla, Integer reviewDays, String description,
                                 Integer expectedRev, String by) {
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("模型名不能为空");
        }
        if (metricName == null || metricName.isBlank()) {
            throw new IllegalArgumentException("指标名不能为空");
        }
        if (reviewDays != null && reviewDays < 0) {
            throw new IllegalArgumentException("复核周期不能是负数");
        }
        boolean allBlank = blankToNull(owner) == null
                && blankToNull(backup) == null
                && blankToNull(sla) == null
                && reviewDays == null
                && blankToNull(description) == null;
        if (allBlank) {
            throw new IllegalArgumentException(
                    "至少填一项：责任人、备用责任人、SLA、复核周期或备注。"
                            + "要撤掉这条记录请点删除。");
        }
        Optional<CairnMetricOwner> existing = find(modelName, metricName);
        Instant now = Instant.now();
        if (existing.isEmpty()) {
            CairnMetricOwner row = new CairnMetricOwner();
            row.setModelName(modelName);
            row.setMetricName(metricName);
            row.setOwner(blankToNull(owner));
            row.setBackup(blankToNull(backup));
            row.setSla(blankToNull(sla));
            row.setReviewDays(reviewDays);
            row.setDescription(blankToNull(description));
            row.setRev(1);
            row.setUpdatedBy(by);
            row.setUpdatedAt(now);
            mapper.insert(row);
            return find(modelName, metricName).orElseThrow();
        }
        CairnMetricOwner current = existing.get();
        int currentRev = current.getRev() == null ? 0 : current.getRev();
        if (expectedRev != null && expectedRev != currentRev) {
            throw OptimisticLockConflictException.version(-1L, expectedRev, currentRev);
        }
        int n = mapper.update(null, new LambdaUpdateWrapper<CairnMetricOwner>()
                .eq(CairnMetricOwner::getModelName, modelName)
                .eq(CairnMetricOwner::getMetricName, metricName)
                .eq(CairnMetricOwner::getRev, currentRev)
                .set(CairnMetricOwner::getOwner, blankToNull(owner))
                .set(CairnMetricOwner::getBackup, blankToNull(backup))
                .set(CairnMetricOwner::getSla, blankToNull(sla))
                .set(CairnMetricOwner::getReviewDays, reviewDays)
                .set(CairnMetricOwner::getDescription, blankToNull(description))
                .set(CairnMetricOwner::getRev, currentRev + 1)
                .set(CairnMetricOwner::getUpdatedBy, by)
                .set(CairnMetricOwner::getUpdatedAt, now));
        if (n == 0) {
            throw OptimisticLockConflictException.version(-1L,
                    expectedRev == null ? currentRev : expectedRev, -1);
        }
        return find(modelName, metricName).orElseThrow();
    }

    /** 删除一条。返回是否确实删了。 */
    public boolean delete(String modelName, String metricName) {
        return mapper.delete(new LambdaQueryWrapper<CairnMetricOwner>()
                .eq(CairnMetricOwner::getModelName, modelName)
                .eq(CairnMetricOwner::getMetricName, metricName)) > 0;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
