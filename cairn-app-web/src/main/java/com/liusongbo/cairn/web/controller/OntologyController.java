package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.CreateDraftRequest;
import com.liusongbo.cairn.web.dto.CreateOntologyRequest;
import com.liusongbo.cairn.web.dto.OntologyStructureRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.service.OntologyService;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 本体 CRUD 与本体版本。 */
@RestController
@RequestMapping("/api/v1")
public class OntologyController {

    private final OntologyService service;

    public OntologyController(OntologyService service) {
        this.service = service;
    }

    @PreAuthorize("@perm.hasAny('cairn.page.ontologies','cairn.page.models')")
    @GetMapping("/ontologies")
    public Result<Map<String, Object>> list() {
        return Result.ok(service.listOntologies());
    }

    @PreAuthorize("@perm.has('cairn.action.ontology.edit')")
    @PostMapping("/ontologies")
    public ResponseEntity<Result<Map<String, Object>>> create(
            @RequestBody(required = false) CreateOntologyRequest req) {
        var body = req == null ? new CreateOntologyRequest(null, null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.createOntology(body)));
    }

    @PreAuthorize("@perm.has('cairn.action.ontology.delete')")
    @DeleteMapping("/ontologies/{name}")
    public Result<Map<String, Object>> delete(@PathVariable String name) {
        return Result.ok(service.deleteOntology(name));
    }

    @PreAuthorize("@perm.has('cairn.page.ontologies')")
    @GetMapping("/ontologies/{name}/versions")
    public Result<Map<String, Object>> versions(@PathVariable String name) {
        return Result.ok(service.listOntologyVersions(name));
    }

    @PreAuthorize("@perm.has('cairn.action.ontology.edit')")
    @PostMapping("/ontologies/{name}/versions")
    public ResponseEntity<Result<Map<String, Object>>> createDraft(
            @PathVariable String name,
            @RequestBody(required = false) CreateDraftRequest req) {
        var body = req == null ? new CreateDraftRequest(null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(
                        service.createOntologyDraft(name, body.doc(), body.by())));
    }

    @PreAuthorize("@perm.has('cairn.page.ontologies')")
    @GetMapping("/ontology-versions/{id}")
    public Result<Map<String, Object>> get(@PathVariable long id) {
        return Result.ok(service.getOntologyVersion(id));
    }

    @PreAuthorize("@perm.has('cairn.action.ontology.edit')")
    @PutMapping("/ontology-versions/{id}")
    public Result<Map<String, Object>> update(
            @PathVariable long id,
            @RequestBody(required = false) UpdateDraftRequest req) {
        return Result.ok(service.updateOntologyDraft(id,
                req == null ? new UpdateDraftRequest(null, null, null) : req));
    }

    @PreAuthorize("@perm.has('cairn.action.ontology.edit')")
    @PostMapping("/ontology-versions/{id}/publish")
    public Result<Map<String, Object>> publish(
            @PathVariable long id,
            @RequestBody(required = false) PublishRequest req) {
        return Result.ok(service.publish(id, req));
    }

    @PreAuthorize("@perm.has('cairn.page.ontologies')")
    @GetMapping("/ontology-versions/{id}/impact")
    public Result<Map<String, Object>> impact(@PathVariable long id) {
        return Result.ok(service.impact(id));
    }

    @PreAuthorize("@perm.has('cairn.page.ontologies')")
    @GetMapping("/ontology-versions/{id}/structure")
    public Result<Map<String, Object>> structureGet(@PathVariable long id) {
        return Result.ok(service.structureGet(id));
    }

    @PreAuthorize("@perm.has('cairn.action.ontology.edit')")
    @PostMapping("/ontology-versions/{id}/structure")
    public Result<Map<String, Object>> structurePost(
            @PathVariable long id,
            @RequestBody(required = false) OntologyStructureRequest req) {
        return Result.ok(service.structurePost(id,
                req == null ? new OntologyStructureRequest(null, null) : req));
    }
}
