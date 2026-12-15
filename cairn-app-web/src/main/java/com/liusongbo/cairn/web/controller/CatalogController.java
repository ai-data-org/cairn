package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.Result;
import com.liusongbo.cairn.web.dto.DataSourceCreateRequest;
import com.liusongbo.cairn.web.dto.DataSourceUpdateRequest;
import com.liusongbo.cairn.web.dto.TryRequest;
import com.liusongbo.cairn.web.service.CatalogService;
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

import java.sql.SQLException;
import java.util.Map;

/** 跨模型搜索、数据源注册、试查。 */
@RestController
@RequestMapping("/api/v1")
public class CatalogController {

    private final CatalogService service;

    public CatalogController(CatalogService service) {
        this.service = service;
    }

    @GetMapping("/search")
    public Result<Map<String, Object>> search(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Integer limit) throws SQLException {
        return Result.ok(service.search(q, kind, limit));
    }

    @PostMapping("/try")
    public Result<Map<String, Object>> tryQuery(
            @RequestBody(required = false) TryRequest req) {
        return Result.ok(service.tryQuery(req == null
                ? new TryRequest(null, null, null, null) : req));
    }

    @GetMapping("/datasources")
    public Result<Map<String, Object>> listDataSources() throws SQLException {
        return Result.ok(service.listDataSources());
    }

    @PostMapping("/datasources")
    public ResponseEntity<Result<Map<String, Object>>> createDataSource(
            @RequestBody(required = false) DataSourceCreateRequest req) throws SQLException {
        var body = req == null
                ? new DataSourceCreateRequest(null, null, null, null, null, null) : req;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Result.created(service.createDataSource(body)));
    }

    @PutMapping("/datasources/{name}")
    public Result<Map<String, Object>> updateDataSource(
            @PathVariable String name,
            @RequestBody(required = false) DataSourceUpdateRequest req) throws SQLException {
        var body = req == null
                ? new DataSourceUpdateRequest(null, null, null, null, null, null, null) : req;
        return Result.ok(service.updateDataSource(name, body));
    }

    @DeleteMapping("/datasources/{name}")
    public Result<Map<String, Object>> deleteDataSource(@PathVariable String name)
            throws SQLException {
        return Result.ok(service.deleteDataSource(name));
    }

    @PostMapping("/datasources/{name}/test")
    public Result<Map<String, Object>> testDataSource(@PathVariable String name)
            throws SQLException {
        return Result.ok(service.testDataSource(name));
    }
}
