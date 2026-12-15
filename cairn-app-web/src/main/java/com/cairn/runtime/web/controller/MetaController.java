package com.cairn.runtime.web.controller;

import com.cairn.runtime.config.ModelAdminServer;
import com.cairn.runtime.web.JsonResponse;
import com.cairn.runtime.web.dto.ConceptListResponse;
import com.cairn.runtime.web.dto.MetaResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;

/**
 * 配置台元信息与概念列表（阶段 1 组 A）。
 *
 * <h2>双通道</h2>
 *
 * <p>新路径 {@code /api/v1/meta}、{@code /api/v1/concepts} 由 Spring MVC 直接路由；
 * 老路径 {@code /admin/meta}、{@code /admin/concepts} 仍由
 * {@link ModelAdminServer} 的老分派接住，但那段代码已改成调用本控制器的
 * {@link #metaData()} / {@link #conceptsData()} —— 两条路径共用一份实现，
 * 老路径的响应形状（无封套）保持不变，直到阶段 5 删除老分派。
 */
@RestController
@RequestMapping("/api/v1")
public class MetaController {

    private final ModelAdminServer server;

    public MetaController(ModelAdminServer server) {
        this.server = server;
    }

    @GetMapping("/meta")
    public ResponseEntity<String> meta() {
        return JsonResponse.ok(metaData());
    }

    /** 服务端自身信息。老路径 {@code /admin/meta} 也调用这里。 */
    public MetaResponse metaData() {
        return new MetaResponse(server.defaultDialect());
    }

    @GetMapping("/concepts")
    public ResponseEntity<String> concepts() throws SQLException {
        return JsonResponse.ok(conceptsData());
    }

    /** 概念列表。老路径 {@code /admin/concepts} 也调用这里。 */
    public ConceptListResponse conceptsData() throws SQLException {
        return server.conceptList();
    }
}
