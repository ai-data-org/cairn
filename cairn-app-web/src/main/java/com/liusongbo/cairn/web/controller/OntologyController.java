package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.Result;
import com.liusongbo.cairn.web.dto.CreateDraftRequest;
import com.liusongbo.cairn.web.dto.CreateOntologyRequest;
import com.liusongbo.cairn.web.dto.OntologyStructureRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.service.OntologyService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.Map;

/** 本体 CRUD 与本体版本。 */
@RestController
@RequestMapping("/api/v1")
public class OntologyController {

    private final OntologyService service;

    public OntologyController(OntologyService service) {
        this.service = service;
    }

    @GetMapping("/ontologies")
    public Result<Map<String, Object>> list() throws SQLException {
        return Result.ok(service.listOntologies());
    }

    @PostMapping("/ontologies")
    public ResponseEntity<Result<Map<String, Object>>> create(
            @RequestBody(required = false) CreateOntologyRequest req) throws SQLException {
        var body = req == null ? new CreateOntologyRequest(null, null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.createOntology(body)));
    }

    @DeleteMapping("/ontologies/{name}")
    public Result<Map<String, Object>> delete(@PathVariable String name) throws SQLException {
        return Result.ok(service.deleteOntology(name));
    }

    @GetMapping("/ontologies/{name}/versions")
    public Result<Map<String, Object>> versions(@PathVariable String name) throws SQLException {
        return Result.ok(service.listOntologyVersions(name));
    }

    @PostMapping("/ontologies/{name}/versions")
    public ResponseEntity<Result<Map<String, Object>>> createDraft(
            @PathVariable String name,
            @RequestBody(required = false) CreateDraftRequest req) throws SQLException {
        var body = req == null ? new CreateDraftRequest(null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(
                        service.createOntologyDraft(name, body.doc(), body.by())));
    }

    @GetMapping("/ontology-versions/{id}")
    public Result<Map<String, Object>> get(@PathVariable long id) throws SQLException {
        return Result.ok(service.getOntologyVersion(id));
    }

    @PutMapping("/ontology-versions/{id}")
    public Result<Map<String, Object>> update(
            @PathVariable long id,
            @RequestBody(required = false) UpdateDraftRequest req) throws SQLException {
        return Result.ok(service.updateOntologyDraft(id,
                req == null ? new UpdateDraftRequest(null, null, null) : req));
    }

    @PostMapping("/ontology-versions/{id}/publish")
    public Result<Map<String, Object>> publish(
            @PathVariable long id,
            @RequestBody(required = false) PublishRequest req) throws SQLException {
        return Result.ok(service.publish(id, req));
    }

    @GetMapping("/ontology-versions/{id}/impact")
    public Result<Map<String, Object>> impact(@PathVariable long id) throws SQLException {
        return Result.ok(service.impact(id));
    }

    @GetMapping("/ontology-versions/{id}/structure")
    public Result<Map<String, Object>> structureGet(@PathVariable long id) throws SQLException {
        return Result.ok(service.structureGet(id));
    }

    @PostMapping("/ontology-versions/{id}/structure")
    public Result<Map<String, Object>> structurePost(
            @PathVariable long id,
            @RequestBody(required = false) OntologyStructureRequest req) throws SQLException {
        return Result.ok(service.structurePost(id,
                req == null ? new OntologyStructureRequest(null, null) : req));
    }
}
