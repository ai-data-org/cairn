package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.web.entity.CairnModel;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.util.ModelDocuments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 已发布模型的统一读取入口：解析、体检（含生效本体）、引用前缀。 */
@Component
public class PublishedModels {

    private static final Logger log = LoggerFactory.getLogger(PublishedModels.class);

    private final CairnModelMapper models;
    private final CairnModelVersionMapper versions;
    private final OntologyRuntime ontologyRuntime;

    public PublishedModels(CairnModelMapper models, CairnModelVersionMapper versions,
                           OntologyRuntime ontologyRuntime) {
        this.models = models;
        this.versions = versions;
        this.ontologyRuntime = ontologyRuntime;
    }

    /** 所有已发布模型，模型名 → 解析后的模型。解析失败跳过并告警。 */
    public Map<String, SemanticModel> all() {
        Map<String, SemanticModel> out = new LinkedHashMap<>();
        for (var summary : listModels()) {
            var published = versions.selectPublishedByModelId(summary.getId());
            if (published == null) {
                continue;
            }
            try {
                out.put(summary.getName(), ModelDocuments.validate(published.getDoc()));
            } catch (IllegalArgumentException e) {
                log.warn("模型「{}」的已发布版本无法解析，跳过：{}",
                        summary.getName(), e.getMessage());
            }
        }
        return out;
    }

    public List<ModelLint.Finding> lintOf(SemanticModel model) {
        return ontologyRuntime.conceptCheckEnabled()
                ? ModelLint.check(model, ontologyRuntime.active(),
                        ontologyRuntime.active().concepts())
                : ModelLint.check(model);
    }

    /** 当前所有已发布模型里引用的 source 前缀。 */
    public TreeSet<String> referencedPrefixes() {
        var used = new TreeSet<String>();
        for (var summary : listModels()) {
            var published = versions.selectPublishedByModelId(summary.getId());
            if (published == null) {
                continue;
            }
            try {
                var model = ModelDocuments.validate(published.getDoc());
                for (var d : model.datasets().values()) {
                    used.add(DataSourceConfig.datasourceOf(d.source()));
                }
            } catch (IllegalArgumentException ignored) {
                // 解析失败的已发布模型不计入
            }
        }
        return used;
    }

    private List<CairnModel> listModels() {
        return models.selectList(new LambdaQueryWrapper<CairnModel>()
                .isNull(CairnModel::getDeletedAt)
                .orderByAsc(CairnModel::getName));
    }
}
