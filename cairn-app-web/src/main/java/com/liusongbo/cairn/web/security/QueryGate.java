package com.liusongbo.cairn.web.security;

import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.SemanticModel;
import tools.jackson.databind.node.ObjectNode;

/**
 * 查询前闸门：在编译前检查一次，返回非 null 表示拒绝本次查询。
 *
 * <p>目前唯一的实现是 IAM DATA 权限维度桥接（{@code IamDataScopeGate}）。
 * 抽象成接口是为了让 {@code CairnQueryService} 不依赖 IAM 包：
 * IAM 关闭时闸门为 null，行为与旧版完全一致。
 */
@FunctionalInterface
public interface QueryGate {

    /**
     * @return null = 放行；非 null = 拒绝（错误体，通常是 403 的 {@code Result} 形状）
     */
    ObjectNode check(SemanticModel model, MetricQuery query, Principal who);
}
