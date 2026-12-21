package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.web.audit.AuditQuery;
import com.liusongbo.cairn.web.audit.RejectionStatsView;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 拒绝统计服务：从审计表按时间窗聚合被拒记录，并结合已发布模型的体检发现
 * 指出受影响的 relationship（路线 L3.3）。
 */
@Service
public class RejectionStatsService {

    private final AuditQuery auditQuery;
    private final PublishedModels publishedModels;

    public RejectionStatsService(AuditQuery auditQuery, PublishedModels publishedModels) {
        this.auditQuery = auditQuery;
        this.publishedModels = publishedModels;
    }

    public RejectionStatsView stats(Integer daysParam) {
        if (!auditQuery.configured()) {
            return RejectionStatsView.unavailable("服务端没有接审计库，查不到拒绝统计。"
                    + "这不等于「没有拒绝」—— 请联系运维开启审计。");
        }
        if (!auditQuery.available()) {
            return RejectionStatsView.unavailable("审计库已连接，但 cairn_audit 表不存在。"
                    + "服务可能刚部署，还没有产生过查询记录。");
        }
        int days = daysParam == null ? 7 : Math.max(1, Math.min(daysParam, 365));
        List<AuditQuery.RejectionRow> rows = auditQuery.rejectionRows(days);
        List<ModelLint.Finding> findings = new ArrayList<>();
        try {
            for (var model : publishedModels.all().values()) {
                findings.addAll(publishedModels.lintOf(model));
            }
        } catch (RuntimeException e) {
            // 模型解析/体检失败不应让拒绝统计不可用；受影响关系留空并保留计数
        }
        return RejectionStatsView.build(days, rows, findings);
    }
}
