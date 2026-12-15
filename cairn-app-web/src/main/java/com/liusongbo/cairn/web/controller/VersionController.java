package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.Result;
import com.liusongbo.cairn.web.dto.EditConceptsRequest;
import com.liusongbo.cairn.web.dto.ModelStructureRequest;
import com.liusongbo.cairn.web.dto.ModelVersionView;
import com.liusongbo.cairn.web.dto.PreviewRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.service.ModelService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.Map;

/** 模型版本：取、改、发布、体检、预览、影响面、结构、概念、血缘。 */
@RestController
@RequestMapping("/api/v1/versions/{id}")
public class VersionController {

    private final ModelService service;

    public VersionController(ModelService service) {
        this.service = service;
    }

    @GetMapping
    public Result<ModelVersionView> get(@PathVariable long id) throws SQLException {
        return Result.ok(service.getVersion(id));
    }

    @PutMapping
    public Result<ModelVersionView> update(@PathVariable long id,
                                           @RequestBody(required = false) UpdateDraftRequest req)
            throws SQLException {
        return Result.ok(service.updateDraft(id,
                req == null ? new UpdateDraftRequest(null, null, null) : req));
    }

    @PostMapping("/publish")
    public Result<Map<String, Object>> publish(
            @PathVariable long id,
            @RequestBody(required = false) PublishRequest req) throws SQLException {
        return Result.ok(service.publish(id, req));
    }

    @PostMapping("/lint")
    public Result<Map<String, Object>> lint(@PathVariable long id) throws SQLException {
        return Result.ok(service.lint(id));
    }

    @PostMapping("/preview")
    public Result<Map<String, Object>> preview(
            @PathVariable long id,
            @RequestBody(required = false) PreviewRequest req) throws SQLException {
        return Result.ok(service.preview(id,
                req == null ? new PreviewRequest(null, null, null) : req));
    }

    @GetMapping("/impact")
    public Result<Map<String, Object>> impact(
            @PathVariable long id,
            @RequestParam(required = false) Integer days,
            @RequestParam(required = false) Integer limit) throws SQLException {
        return Result.ok(service.impact(id, days, limit));
    }

    @GetMapping("/structure")
    public Result<Map<String, Object>> structureGet(@PathVariable long id) throws SQLException {
        return Result.ok(service.modelStructureGet(id));
    }

    @PostMapping("/structure")
    public Result<Map<String, Object>> structurePost(
            @PathVariable long id,
            @RequestBody(required = false) ModelStructureRequest req) throws SQLException {
        return Result.ok(service.modelStructurePost(id,
                req == null ? new ModelStructureRequest(null, null, null, null, null) : req));
    }

    @PostMapping("/concepts")
    public Result<Map<String, Object>> concepts(
            @PathVariable long id,
            @RequestBody(required = false) EditConceptsRequest req) throws SQLException {
        return Result.ok(service.editConcepts(id,
                req == null ? new EditConceptsRequest(null) : req));
    }

    @GetMapping("/lineage")
    public Result<Map<String, Object>> lineage(
            @PathVariable long id,
            @RequestParam(required = false) String metric,
            @RequestParam(required = false) String field) throws SQLException {
        return Result.ok(service.lineage(id, metric, field));
    }
}
