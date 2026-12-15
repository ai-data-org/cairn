package com.liusongbo.cairn.web.config;

/**
 * 一个模型版本的存储形态。
 *
 * <h2>为什么内容是 String（Ossie YAML 原文）而不是结构化字段</h2>
 *
 * <p>存原文有三个好处：
 * <ol>
 *   <li><b>与文件导入导出同格式。</b>用户在编辑器里看到的就是能直接
 *       保存成文件的 YAML，迁移无摩擦</li>
 *   <li><b>规范演进不牵动存储。</b>Ossie 还是 0.3.0.dev0，字段会变。
 *       存结构化字段的话，规范一改就要迁移表</li>
 *   <li><b>审计友好。</b>「v3 与 v4 的差异」就是两个字符串的 diff</li>
 * </ol>
 *
 * <p>代价是：查询「哪些模型用了 orders 这张表」需要解析每个版本。
 * 那类需求不常见，且可以加索引表解决 —— 而不该为此把存储结构复杂化。
 *
 * @param id         版本 id
 * @param modelId    所属模型
 * @param versionNo  版本号，同一模型内递增
 * @param status     状态
 * @param doc        Ossie 文档原文
 * @param rev        乐观锁版本号。保存时提交它，不匹配即为冲突
 */
public record ModelVersion(
        long id,
        long modelId,
        int versionNo,
        Status status,
        String doc,
        int rev,
        String createdBy,
        String updatedBy
) {

    public enum Status {
        /** 编辑中。不能被 /query 使用（ADR-0010）。 */
        DRAFT,
        /** 已发布。同一模型同时只有一个。 */
        PUBLISHED,
        /** 曾经发布过、后来被替换。保留供追溯。 */
        ARCHIVED
    }

    public ModelVersion {
        if (doc == null || doc.isBlank()) {
            throw new IllegalArgumentException("模型文档不能为空");
        }
        if (status == null) {
            status = Status.DRAFT;
        }
    }

    public boolean isPublished() {
        return status == Status.PUBLISHED;
    }
}
