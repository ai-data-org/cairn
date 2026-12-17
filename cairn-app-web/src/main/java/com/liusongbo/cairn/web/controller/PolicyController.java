package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.PolicyCheckRequest;
import com.liusongbo.cairn.web.dto.PolicyReorderRequest;
import com.liusongbo.cairn.web.dto.PolicyRuleSaveRequest;
import com.liusongbo.cairn.web.dto.SavePolicyRequest;
import com.liusongbo.cairn.web.service.PolicyService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** 权限策略：读、写、结构化、试算。 */
@RestController
@RequestMapping("/api/v1/policy")
public class PolicyController {

    private final PolicyService service;

    public PolicyController(PolicyService service) {
        this.service = service;
    }

    @GetMapping
    public Result<Map<String, Object>> get() {
        return Result.ok(service.getPolicy());
    }

    @PutMapping
    public Result<Map<String, Object>> save(
            @RequestBody(required = false) SavePolicyRequest req) {
        return Result.ok(service.savePolicy(req == null
                ? new SavePolicyRequest(null, null, null) : req));
    }

    @GetMapping("/matrix")
    public Result<Map<String, Object>> matrix(
            @RequestParam(required = false) String model) {
        return Result.ok(service.matrix(model));
    }

    @GetMapping("/rules")
    public Result<Map<String, Object>> listRules() {
        return Result.ok(service.listRules());
    }

    @PostMapping("/rules")
    public ResponseEntity<Result<Map<String, Object>>> createRule(
            @RequestBody(required = false) PolicyRuleSaveRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.createRule(req == null
                        ? new PolicyRuleSaveRequest(null, null, null, null, null, null,
                        null, null, null) : req)));
    }

    @PutMapping("/rules/{id}")
    public Result<Map<String, Object>> updateRule(
            @PathVariable long id,
            @RequestBody(required = false) PolicyRuleSaveRequest req) {
        return Result.ok(service.updateRule(id, req == null
                ? new PolicyRuleSaveRequest(null, null, null, null, null, null,
                null, null, null) : req));
    }

    @DeleteMapping("/rules/{id}")
    public Result<Map<String, Object>> deleteRule(
            @PathVariable long id,
            @RequestParam(required = false) Integer rev,
            @RequestParam(required = false) String by) {
        return Result.ok(service.deleteRule(id, rev, by));
    }

    @PostMapping("/rules/reorder")
    public Result<Map<String, Object>> reorderRules(
            @RequestBody(required = false) PolicyReorderRequest req) {
        return Result.ok(service.reorderRules(req == null
                ? new PolicyReorderRequest(null, null, null) : req));
    }

    @PutMapping("/rules/reorder")
    public ResponseEntity<Result<?>> reorderRulesWrongPut() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(Result.error("method", "只支持 POST"));
    }

    @DeleteMapping("/rules/reorder")
    public ResponseEntity<Result<?>> reorderRulesWrongDelete() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(Result.error("method", "只支持 POST"));
    }

    @PostMapping("/structure")
    public Result<Map<String, Object>> structure(
            @RequestBody(required = false) JsonNode body) {
        JsonNode parsed = body == null ? null : body.get("parsed");
        return Result.ok(service.structure(parsed));
    }

    @PostMapping("/check")
    public Result<Map<String, Object>> check(
            @RequestBody(required = false) PolicyCheckRequest req) {
        return Result.ok(service.check(req == null
                ? new PolicyCheckRequest(null, null, null, null, null, null) : req));
    }
}
