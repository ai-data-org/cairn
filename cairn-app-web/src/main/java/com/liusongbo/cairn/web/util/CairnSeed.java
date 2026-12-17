package com.liusongbo.cairn.web.util;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.web.entity.CairnAccessPolicy;
import com.liusongbo.cairn.web.entity.CairnModel;
import com.liusongbo.cairn.web.entity.CairnModelVersion;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

/**
 * 启动期共享数据：默认模型与策略读取。
 *
 * <p>容器外的启动器（web {@code Main}、MCP）与 Spring 启动 runner 共用这套逻辑，
 * 保证两边读到的初始数据一致。
 */
public final class CairnSeed {

    private static final int POLICY_SINGLETON_ID = 1;

    private CairnSeed() {
    }

    /** 默认模型：没有 default 时建模型 + 一个占位草稿。幂等。 */
    public static void ensureDefaultModel(CairnModelMapper models, CairnModelVersionMapper versions) {
        if (findModelByName(models, "default") != null) {
            return;
        }
        CairnModel m = new CairnModel();
        m.setName("default");
        m.setDescription("默认模型");
        m.setCreatedAt(Instant.now());
        models.insert(m);
        long id = m.getId();

        String doc = """
                version: "0.3.0.dev0"
                name: default
                description: 空模型，请在编辑器里补充数据集与指标
                datasets:
                  - name: placeholder
                    source: your_schema.your_table
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                """;
        ModelDocuments.validate(doc);
        Instant now = Instant.now();
        CairnModelVersion v = new CairnModelVersion();
        v.setModelId(id);
        v.setVersionNo(1);
        v.setStatus(CairnModelVersion.Status.DRAFT);
        v.setDoc(doc);
        v.setRev(1);
        v.setCreatedBy("system");
        v.setCreatedAt(now);
        v.setUpdatedBy("system");
        v.setUpdatedAt(now);
        versions.insert(v);
    }

    /** 当前策略元数据（旧单行表）。需要规则表时用 {@link PolicyStore#currentMeta}。 */
    public static PolicyDoc currentPolicy(CairnAccessPolicyMapper mapper) {
        return PolicyStore.currentMeta(mapper);
    }

    /**
     * 加载并解析策略（规则表 + 元数据）。从未配置时返回全拒。
     * 老库只有 doc 时自动迁移到规则表。
     *
     * @throws PolicyLoader.PolicyFormatException 库里的数据解析不了
     */
    public static RuleBasedPolicy loadPolicy(CairnAccessPolicyMapper mapper,
                                             CairnPolicyRuleMapper ruleMapper) {
        return PolicyStore.load(mapper, ruleMapper);
    }

    /**
     * 兼容旧调用：只给了元数据 Mapper 时按 doc 原文解析（不读规则表）。
     *
     * @deprecated 用 {@link #loadPolicy(CairnAccessPolicyMapper, CairnPolicyRuleMapper)}
     */
    @Deprecated
    public static RuleBasedPolicy loadPolicy(CairnAccessPolicyMapper mapper) {
        PolicyDoc d = currentPolicy(mapper);
        if (d.isEmpty()) {
            return RuleBasedPolicy.empty();
        }
        return PolicyLoader.load(d.doc(), "cairn_access_policy");
    }

    /** 策略文档及元数据。 */
    public record PolicyDoc(String doc, int rev, String updatedBy, Instant updatedAt) {
        public boolean isEmpty() {
            return doc == null || doc.isBlank();
        }
    }

    private static CairnModel findModelByName(CairnModelMapper models, String name) {
        return models.selectOne(new LambdaQueryWrapper<CairnModel>()
                .eq(CairnModel::getName, name)
                .isNull(CairnModel::getDeletedAt));
    }
}
