package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.dto.DataSourceCreateRequest;
import com.liusongbo.cairn.web.dto.DataSourceUpdateRequest;
import com.liusongbo.cairn.web.dto.TryRequest;
import com.liusongbo.cairn.web.service.CatalogService;
import com.liusongbo.cairn.web.service.DataSourceService;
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

/** 跨模型搜索、数据源注册、试查。 */
@RestController
@RequestMapping("/api/v1")
public class CatalogController {

    private final CatalogService service;
    private final DataSourceService dataSourceService;

    public CatalogController(CatalogService service, DataSourceService dataSourceService) {
        this.service = service;
        this.dataSourceService = dataSourceService;
    }

    @PreAuthorize("@perm.hasAny('cairn.page.models','cairn.page.ontologies','cairn.page.lineage','cairn.page.try','cairn.page.policy','cairn.page.audit','cairn.page.governance','cairn.page.datasources')")
    @GetMapping("/search")
    public Result<Map<String, Object>> search(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Integer limit) {
        return Result.ok(service.search(q, kind, limit));
    }

    @PreAuthorize("@perm.has('cairn.page.try')")
    @PostMapping("/try")
    public Result<Map<String, Object>> tryQuery(
            @RequestBody(required = false) TryRequest req) {
        return Result.ok(service.tryQuery(req == null
                ? new TryRequest(null, null, null, null) : req));
    }

    @PreAuthorize("@perm.has('cairn.page.datasources')")
    @GetMapping("/datasources")
    public Result<Map<String, Object>> listDataSources() {
        return Result.ok(dataSourceService.listDataSources());
    }

    @PreAuthorize("@perm.has('cairn.action.datasource.manage')")
    @PostMapping("/datasources")
    public ResponseEntity<Result<Map<String, Object>>> createDataSource(
            @RequestBody(required = false) DataSourceCreateRequest req) {
        var body = req == null
                ? new DataSourceCreateRequest(null, null, null, null, null, null,
                        null, null, null, null, null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(dataSourceService.createDataSource(body)));
    }

    @PreAuthorize("@perm.has('cairn.action.datasource.manage')")
    @PutMapping("/datasources/{name}")
    public Result<Map<String, Object>> updateDataSource(
            @PathVariable String name,
            @RequestBody(required = false) DataSourceUpdateRequest req) {
        var body = req == null
                ? new DataSourceUpdateRequest(null, null, null, null, null, null,
                        null, null, null, null, null, null, null) : req;
        return Result.ok(dataSourceService.updateDataSource(name, body));
    }

    @PreAuthorize("@perm.has('cairn.action.datasource.manage')")
    @DeleteMapping("/datasources/{name}")
    public Result<Map<String, Object>> deleteDataSource(@PathVariable String name) {
        return Result.ok(dataSourceService.deleteDataSource(name));
    }

    @PreAuthorize("@perm.has('cairn.action.datasource.test')")
    @PostMapping("/datasources/{name}/test")
    public Result<Map<String, Object>> testDataSource(@PathVariable String name) {
        return Result.ok(dataSourceService.testDataSource(name));
    }
}
