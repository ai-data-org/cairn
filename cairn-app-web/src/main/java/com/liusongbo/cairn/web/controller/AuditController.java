package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.audit.RejectionStatsView;
import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.AuditPageResponse;
import com.liusongbo.cairn.web.service.AuditService;
import com.liusongbo.cairn.web.service.RejectionStatsService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;


/** 审计查询。 */
@RestController
@RequestMapping("/api/v1")
public class AuditController {

    private final AuditService service;
    private final RejectionStatsService rejectionStatsService;

    public AuditController(AuditService service, RejectionStatsService rejectionStatsService) {
        this.service = service;
        this.rejectionStatsService = rejectionStatsService;
    }

    @PreAuthorize("@perm.has('cairn.page.audit')")
    @GetMapping("/audit")
    public Result<AuditPageResponse> audit(
            @RequestParam(required = false) Integer days,
            @RequestParam(required = false) String user,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return Result.ok(service.query(days, user, outcome, q, page, size));
    }

    /**
     * 拒绝统计：按拒绝原因聚合最近 N 天的被拒查询，给出「谁来修、怎么修、
     * 哪些 relationship 受影响」。把拒绝变成一份模型修复清单（路线 L3.3）。
     */
    @PreAuthorize("@perm.has('cairn.page.audit')")
    @GetMapping("/audit/rejection-stats")
    public Result<RejectionStatsView> rejectionStats(
            @RequestParam(required = false) Integer days) {
        return Result.ok(rejectionStatsService.stats(days));
    }
}
