package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.service.ModelService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 跨模型血缘。 */
@RestController
@RequestMapping("/api/v1")
public class LineageController {

    private final ModelService service;

    public LineageController(ModelService service) {
        this.service = service;
    }

    @PreAuthorize("@perm.hasAny('cairn.page.lineage','cairn.page.models')")
    @GetMapping("/lineage")
    public Result<Map<String, Object>> lineage() {
        return Result.ok(service.crossModelLineage());
    }
}
