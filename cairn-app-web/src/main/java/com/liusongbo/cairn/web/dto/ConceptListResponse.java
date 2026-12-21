package com.liusongbo.cairn.web.dto;

import java.util.List;

/**
 * {@code GET /api/v1/concepts} 的响应体。
 *
 * <p>没配本体时 {@code empty=true} 且 {@code concepts=[]} —— 那是合法状态，
 * 不是错误，只是概念归属功能用不了。
 *
 * @param ontologyName     当前生效本体名（未配置时为空本体的占位名）
 * @param empty            当前生效本体没有概念
 * @param concepts         概念列表（引用计数来自扫描全部已发布模型）
 * @param danglingRefCount 悬空引用条数
 * @param dangling         悬空引用逐字段明细
 */
public record ConceptListResponse(
        String ontologyName,
        boolean empty,
        List<ConceptView> concepts,
        int danglingRefCount,
        List<DanglingRef> dangling) {
}
