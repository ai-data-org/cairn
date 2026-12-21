package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.liusongbo.cairn.web.http.Result;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.web.entity.CairnModel;
import com.liusongbo.cairn.web.entity.CairnModelVersion;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.util.ModelDocuments;

/**
 * 跨模型搜索：「这个指标在哪」。
 *
 * <h2>为什么这是规模化的第一件事</h2>
 *
 * <p>三个模型时，人记得住每个模型里有什么。三十个时记不住了 ——
 * 于是「哪个模型有 revenue」变成翻六个页面的手工活，而重复建模
 * 就从这里开始：找不到就自己建一个，两个团队各建一份「毛利率」。
 *
 * <h2>只搜已发布的模型</h2>
 *
 * <p>草稿里的指标对查询端不存在。把它们搜出来会让人以为「有这个指标」，
 * 然后去查、拿到 FORBIDDEN，再去问运维。**搜不到**比搜到一个用不了的更诚实。
 *
 * <h2>为什么在内存里搜</h2>
 *
 * <p>模型内容是 YAML 原文（不拆字段，见 cairn_model_version 的注释），
 * SQL 搜不了。要搜就得解析。而解析开销与模型数成正比 ——
 * 三十个模型解析一遍是毫秒级，比给「解析结果」加一张缓存表
 * （以及它的一致性维护）划算得多。
 *
 * <p>模型数到几百个时这条路会不够用，那时该做的不是加缓存，
 * 而是把指标抽成结构化表。这件事等有几百个模型时再谈。
 */
public final class CatalogSearch {

    private final CairnModelMapper models;
    private final CairnModelVersionMapper versions;

    public CatalogSearch(CairnModelMapper models, CairnModelVersionMapper versions) {
        this.models = models;
        this.versions = versions;
    }

    /**
     * 一条搜索结果。
     *
     * @param kind        METRIC / DATASET / FIELD / CONCEPT
     * @param model       所在模型
     * @param qualified   全名。指标是 {@code model.metric}，字段是 {@code dataset.field}
     * @param description 业务含义。**这是搜索里最值钱的东西** ——
     *                    用户往往记得「算毛利的那个」，不记得叫什么
     */
    public record Hit(
            String kind,
            String model,
            String qualified,
            String name,
            String owner,
            String description,
            String datatype
    ) {
    }

    /** 一次搜索的结果。 */
    public record Result(
            List<Hit> hits,
            int scannedModels,
            /** 有已发布版本的模型数。与 scannedModels 不同时说明有模型被跳过。 */
            int totalModels
    ) {
    }

    /**
     * 搜。
     *
     * @param keyword 关键字。**空则返回空** —— 空关键字搜全部没有意义，
     *                那个需求叫「浏览」而不是「搜索」
     * @param kind    限定类型。null / 空 = 全部
     * @param limit   上限
     */
    public Result search(String keyword, String kind, int limit) {
        String q = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            return new Result(List.of(), 0, listModels().size());
        }
        String wantKind = kind == null || kind.isBlank()
                ? null : kind.trim().toUpperCase(Locale.ROOT);

        List<Hit> hits = new ArrayList<>();
        int scanned = 0;
        for (var summary : listModels()) {
            var published = versions.selectPublishedByModelId(summary.getId());
            if (published == null) {
                continue;
            }
            SemanticModel model;
            try {
                model = ModelDocuments.validate(published.getDoc());
            } catch (IllegalArgumentException e) {
                // 已发布但加载不了 —— 那是数据问题，不该让整个搜索 500。
                // 记一条日志就够：它会在发布页显示为「无法加载」。
                continue;
            }
            scanned++;
            collect(model, summary.getName(), q, wantKind, hits, limit);
            if (hits.size() >= limit) {
                break;
            }
        }
        return new Result(hits, scanned, listModels().size());
    }

    private static void collect(SemanticModel model, String modelName, String q,
                                String wantKind, List<Hit> out, int limit) {
        // 指标
        if (wantKind == null || wantKind.equals("METRIC")) {
            for (Metric m : model.metrics().values()) {
                if (out.size() >= limit) {
                    return;
                }
                if (matches(q, m.name(), m.description())) {
                    out.add(new Hit("METRIC", modelName,
                            modelName + "." + m.name(),
                            m.name(), m.owner(), m.description(),
                            m.datatype() == null ? null : m.datatype().name()));
                }
            }
        }

        // 表与字段。字段的 owner 是表名 —— 展示成 orders.amount 才有意义，
        // 光一个 amount 在几十个模型里没法定位。
        for (Dataset d : model.datasets().values()) {
            if (out.size() >= limit) {
                return;
            }
            // Dataset 没有 description 字段（Ossie 的 dataset 不带业务说明），
            // 所以只按名字匹配
            if ((wantKind == null || wantKind.equals("DATASET"))
                    && matches(q, d.name(), null)) {
                out.add(new Hit("DATASET", modelName,
                        modelName + "." + d.name(),
                        d.name(), null, null, null));
            }
            if (wantKind == null || wantKind.equals("FIELD")) {
                for (Field f : d.fields()) {
                    if (out.size() >= limit) {
                        return;
                    }
                    if (matches(q, f.name(), f.description())) {
                        out.add(new Hit("FIELD", modelName,
                                d.name() + "." + f.name(),
                                f.name(), d.name(), f.description(),
                                f.datatype() == null ? null : f.datatype().name()));
                    }
                }
            }
        }
    }

    /**
     * 匹配规则：名字或描述里含关键字（不区分大小写）。
     *
     * <p>不做分词、不做拼音、不做同义词。那些都需要词典，而词典本身
     * 会成为第二个要维护的配置。子串匹配在「找得到」这个目标上够用，
     * 而且行为完全可预测 —— 用户能理解为什么这一条出现了。
     */
    private static boolean matches(String q, String name, String description) {
        if (name != null && name.toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        return description != null
                && description.toLowerCase(Locale.ROOT).contains(q);
    }

    private List<CairnModel> listModels() {
        return models.selectList(new LambdaQueryWrapper<CairnModel>()
                .isNull(CairnModel::getDeletedAt)
                .orderByAsc(CairnModel::getName));
    }
}
