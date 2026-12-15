package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.Result;
import com.liusongbo.cairn.web.dto.PolicyCheckRequest;
import com.liusongbo.cairn.web.dto.SavePolicyRequest;
import com.liusongbo.cairn.web.service.PolicyService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.sql.SQLException;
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
    public Result<Map<String, Object>> get() throws SQLException {
        return Result.ok(service.getPolicy());
    }

    @PutMapping
    public Result<Map<String, Object>> save(
            @RequestBody(required = false) SavePolicyRequest req) throws SQLException {
        return Result.ok(service.savePolicy(req == null
                ? new SavePolicyRequest(null, null, null) : req));
    }

    @PostMapping("/structure")
    public Result<Map<String, Object>> structure(
            @RequestBody(required = false) JsonNode body) {
        JsonNode parsed = body == null ? null : body.get("parsed");
        return Result.ok(service.structure(parsed));
    }

    @PostMapping("/check")
    public Result<Map<String, Object>> check(
            @RequestBody(required = false) PolicyCheckRequest req) throws SQLException {
        return Result.ok(service.check(req == null
                ? new PolicyCheckRequest(null, null, null, null, null, null) : req));
    }
}
