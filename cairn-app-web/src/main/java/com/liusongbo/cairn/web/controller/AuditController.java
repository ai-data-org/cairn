package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.AuditPageResponse;
import com.liusongbo.cairn.web.service.AuditService;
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

    public AuditController(AuditService service) {
        this.service = service;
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
}
