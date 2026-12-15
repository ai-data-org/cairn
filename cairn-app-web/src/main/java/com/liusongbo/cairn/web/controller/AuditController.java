package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.Result;
import com.liusongbo.cairn.web.service.AuditService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.Map;

/** 审计查询。 */
@RestController
@RequestMapping("/api/v1")
public class AuditController {

    private final AuditService service;

    public AuditController(AuditService service) {
        this.service = service;
    }

    @GetMapping("/audit")
    public Result<Map<String, Object>> audit(
            @RequestParam(required = false) String days,
            @RequestParam(required = false) String user,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) throws SQLException {
        return Result.ok(service.query(
                parseIntOr(days, 7), user, outcome, q,
                parseIntOr(page, 1), parseIntOr(size, 50)));
    }

    private static Integer parseIntOr(String s, int fallback) {
        if (s == null || s.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
