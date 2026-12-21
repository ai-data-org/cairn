package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.service.IamDirectoryService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * IAM 目录端点（阶段 4）：策略编辑器与治理页的角色 / 用户选择器。
 *
 * <p>需要编辑策略的功能权限 {@code cairn.action.policy.edit}：目录本身不是机密，
 * 但暴露全量用户列表等于给了一个账号枚举接口，只给能配策略的人。
 *
 * <p>IAM 未启用或缺少服务客户端密钥时返回 {@code {enabled:false, ...空列表}}（200），
 * 前端据此回退为纯文本输入；IAM 不可用返回 503 {@code iam_unavailable}。
 */
@RestController
@RequestMapping("/api/v1/iam")
public class IamDirectoryController {

    private final IamDirectoryService service;

    public IamDirectoryController(IamDirectoryService service) {
        this.service = service;
    }

    @PreAuthorize("@perm.has('cairn.action.policy.edit')")
    @GetMapping("/roles")
    public Result<Map<String, Object>> roles() {
        return Result.ok(service.roles());
    }

    @PreAuthorize("@perm.has('cairn.action.policy.edit')")
    @GetMapping("/users")
    public Result<Map<String, Object>> users(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer limit) {
        return Result.ok(service.users(keyword, limit));
    }
}
