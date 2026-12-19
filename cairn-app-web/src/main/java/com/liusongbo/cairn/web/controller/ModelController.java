package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.CreateDraftRequest;
import com.liusongbo.cairn.web.dto.CreateModelRequest;
import com.liusongbo.cairn.web.dto.CreateModelResponse;
import com.liusongbo.cairn.web.dto.DeleteModelResponse;
import com.liusongbo.cairn.web.dto.ModelListResponse;
import com.liusongbo.cairn.web.dto.ModelVersionView;
import com.liusongbo.cairn.web.dto.VersionListResponse;
import com.liusongbo.cairn.web.service.ModelService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;


/** 模型与版本列表/创建/删除。 */
@RestController
@RequestMapping("/api/v1")
public class ModelController {

    private final ModelService service;

    public ModelController(ModelService service) {
        this.service = service;
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.try','cairn.page.lineage')")
    @GetMapping("/models")
    public Result<ModelListResponse> list(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return Result.ok(service.listModels(q, status, page, size));
    }

    @PreAuthorize("@perm.has('cairn.action.model.edit')")
    @PostMapping("/models")
    public ResponseEntity<Result<CreateModelResponse>> create(
            @Valid @RequestBody CreateModelRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.createModel(req.name(), req.description(), req.by())));
    }

    @PreAuthorize("@perm.has('cairn.action.model.delete')")
    @DeleteMapping("/models/{name}")
    public Result<DeleteModelResponse> delete(@PathVariable String name) {
        return Result.ok(service.deleteModel(name));
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.try','cairn.page.lineage')")
    @GetMapping("/models/{name}/versions")
    public Result<VersionListResponse> versions(@PathVariable String name) {
        return Result.ok(service.listVersions(name));
    }

    @PreAuthorize("@perm.has('cairn.action.model.edit')")
    @PostMapping("/models/{name}/versions")
    public ResponseEntity<Result<ModelVersionView>> createDraft(
            @PathVariable String name,
            @RequestBody(required = false) CreateDraftRequest req) {
        var body = req == null ? new CreateDraftRequest(null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.createDraft(name, body.doc(), body.by())));
    }
}
