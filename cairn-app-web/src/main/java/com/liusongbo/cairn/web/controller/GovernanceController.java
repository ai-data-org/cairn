package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.RequestValidationException;
import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.CommentCreateRequest;
import com.liusongbo.cairn.web.dto.OwnerSaveRequest;
import com.liusongbo.cairn.web.service.GovernanceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 治理：健康度、责任人、评论。 */
@RestController
@RequestMapping("/api/v1")
public class GovernanceController {

    private final GovernanceService service;

    public GovernanceController(GovernanceService service) {
        this.service = service;
    }

    // ── 健康度 ──

    @PreAuthorize("@perm.has('cairn.page.governance')")
    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        return Result.ok(service.healthAll());
    }

    @PreAuthorize("@perm.has('cairn.action.health.run')")
    @PostMapping("/health/run")
    public Result<Map<String, Object>> healthRun() {
        return Result.ok(service.healthRun());
    }

    @PreAuthorize("@perm.has('cairn.page.governance')")
    @GetMapping("/health/history")
    public Result<Map<String, Object>> healthHistory(
            @RequestParam(required = false) String model,
            @RequestParam(required = false, defaultValue = "30") String days) {
        Integer parsed;
        try {
            parsed = Integer.parseInt(days.trim());
        } catch (NumberFormatException e) {
            throw new RequestValidationException(400, "bad_request", "days 不是数字");
        }
        return Result.ok(service.healthHistory(model, parsed));
    }

    // ── 责任人 ──

    @PreAuthorize("@perm.has('cairn.page.governance')")
    @GetMapping("/owners")
    public Result<Map<String, Object>> listOwners(
            @RequestParam(required = false, defaultValue = "true") String reconcile) {
        return Result.ok(service.listOwners(!"false".equalsIgnoreCase(reconcile)));
    }

    @PreAuthorize("@perm.has('cairn.action.governance.edit')")
    @PutMapping("/owners")
    public Result<Map<String, Object>> saveOwner(
            @RequestBody(required = false) OwnerSaveRequest req) {
        return Result.ok(service.saveOwner(req == null
                ? new OwnerSaveRequest(null, null, null, null, null, null, null, null, null)
                : req));
    }

    @PreAuthorize("@perm.has('cairn.action.governance.edit')")
    @DeleteMapping("/owners/{model}/{metric}")
    public Result<Map<String, Object>> deleteOwner(@PathVariable String model,
                                                   @PathVariable String metric) {
        return Result.ok(service.deleteOwner(model, metric));
    }

    // ── 评论 ──

    @PreAuthorize("@perm.has('cairn.page.governance')")
    @GetMapping("/comments")
    public Result<Map<String, Object>> listComments(
            @RequestParam(required = false) String subject) {
        return Result.ok(service.listComments(subject));
    }

    @PreAuthorize("@perm.has('cairn.action.governance.edit')")
    @PostMapping("/comments")
    public ResponseEntity<Result<Map<String, Object>>> addComment(
            @RequestBody(required = false) CommentCreateRequest req) {
        var body = req == null ? new CommentCreateRequest(null, null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.addComment(body)));
    }

    @PreAuthorize("@perm.has('cairn.page.governance')")
    @GetMapping("/comments/for-model")
    public Result<Map<String, Object>> commentsForModel(
            @RequestParam(required = false) String model) {
        return Result.ok(service.commentsForModel(model));
    }
}
