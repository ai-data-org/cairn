package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.Result;
import com.liusongbo.cairn.web.dto.ConceptListResponse;
import com.liusongbo.cairn.web.dto.MetaResponse;
import com.liusongbo.cairn.web.service.MetaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;

/** 配置台元信息与概念列表。 */
@RestController
@RequestMapping("/api/v1")
public class MetaController {

    private final MetaService service;

    public MetaController(MetaService service) {
        this.service = service;
    }

    @GetMapping("/meta")
    public Result<MetaResponse> meta() {
        return Result.ok(new MetaResponse(service.defaultDialect()));
    }

    @GetMapping("/concepts")
    public Result<ConceptListResponse> concepts() throws SQLException {
        return Result.ok(service.conceptList());
    }
}
