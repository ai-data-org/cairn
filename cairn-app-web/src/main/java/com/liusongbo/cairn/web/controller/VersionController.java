package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.EditConceptsRequest;
import com.liusongbo.cairn.web.dto.ModelStructureRequest;
import com.liusongbo.cairn.web.dto.ModelVersionView;
import com.liusongbo.cairn.web.dto.PreviewRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.service.ModelService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 模型版本：取、改、发布、体检、预览、影响面、结构、概念、血缘。 */
@RestController
@RequestMapping("/api/v1/versions/{id}")
public class VersionController {

    private final ModelService service;

    public VersionController(ModelService service) {
        this.service = service;
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.try','cairn.page.lineage')")
    @GetMapping
    public Result<ModelVersionView> get(@PathVariable long id) {
        return Result.ok(service.getVersion(id));
    }

    @PreAuthorize("@perm.has('cairn.action.model.edit')")
    @PutMapping
    public Result<ModelVersionView> update(@PathVariable long id,
                                           @RequestBody(required = false) UpdateDraftRequest req) {
        return Result.ok(service.updateDraft(id,
                req == null ? new UpdateDraftRequest(null, null, null) : req));
    }

    @PreAuthorize("@perm.has('cairn.action.model.edit')")
    @PostMapping("/publish")
    public Result<Map<String, Object>> publish(
            @PathVariable long id,
            @RequestBody(required = false) PublishRequest req) {
        return Result.ok(service.publish(id, req));
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.try')")
    @PostMapping("/lint")
    public Result<Map<String, Object>> lint(@PathVariable long id) {
        return Result.ok(service.lint(id));
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.try')")
    @PostMapping("/preview")
    public Result<Map<String, Object>> preview(
            @PathVariable long id,
            @RequestBody(required = false) PreviewRequest req) {
        return Result.ok(service.preview(id,
                req == null ? new PreviewRequest(null, null, null) : req));
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.lineage')")
    @GetMapping("/impact")
    public Result<Map<String, Object>> impact(
            @PathVariable long id,
            @RequestParam(required = false) Integer days,
            @RequestParam(required = false) Integer limit) {
        return Result.ok(service.impact(id, days, limit));
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.try')")
    @GetMapping("/structure")
    public Result<Map<String, Object>> structureGet(@PathVariable long id) {
        return Result.ok(service.modelStructureGet(id));
    }

    @PreAuthorize("@perm.has('cairn.action.model.edit')")
    @PostMapping("/structure")
    public Result<Map<String, Object>> structurePost(
            @PathVariable long id,
            @RequestBody(required = false) ModelStructureRequest req) {
        return Result.ok(service.modelStructurePost(id,
                req == null ? new ModelStructureRequest(null, null, null, null, null) : req));
    }

    @PreAuthorize("@perm.has('cairn.action.model.edit')")
    @PostMapping("/concepts")
    public Result<Map<String, Object>> concepts(
            @PathVariable long id,
            @RequestBody(required = false) EditConceptsRequest req) {
        return Result.ok(service.editConcepts(id,
                req == null ? new EditConceptsRequest(null) : req));
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.lineage')")
    @GetMapping("/lineage")
    public Result<Map<String, Object>> lineage(
            @PathVariable long id,
            @RequestParam(required = false) String metric,
            @RequestParam(required = false) String field) {
        return Result.ok(service.lineage(id, metric, field));
    }
}
