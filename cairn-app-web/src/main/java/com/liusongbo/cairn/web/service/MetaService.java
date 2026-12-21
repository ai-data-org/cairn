package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.ossie.ConceptReferences;
import com.liusongbo.cairn.web.dto.ConceptListResponse;
import com.liusongbo.cairn.web.dto.ConceptView;
import com.liusongbo.cairn.web.dto.DanglingRef;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** 配置台元信息（方言）与概念列表（编辑器下拉与层级展示用）。 */
@Service
public class MetaService {

    private final String configuredDialect;
    private final boolean iamEnabled;
    private final OntologyRuntime ontologyRuntime;
    private final PublishedModels publishedModels;
    private final DataSourceRuntime dataSourceRuntime;

    public MetaService(@Value("${cairn.admin-dialect:postgresql}") String defaultDialect,
                       @Value("${cairn.iam.enabled:false}") boolean iamEnabled,
                       OntologyRuntime ontologyRuntime,
                       PublishedModels publishedModels,
                       DataSourceRuntime dataSourceRuntime) {
        this.configuredDialect = defaultDialect;
        this.iamEnabled = iamEnabled;
        this.ontologyRuntime = ontologyRuntime;
        this.publishedModels = publishedModels;
        this.dataSourceRuntime = dataSourceRuntime;
    }

    /** 当前默认方言：注册表里只有一个方言时跟随注册表（热更新后立即变化）。 */
    public String defaultDialect() {
        return dataSourceRuntime != null && dataSourceRuntime.registryDriven()
                ? dataSourceRuntime.activeDialect()
                : configuredDialect;
    }

    public boolean iamEnabled() {
        return iamEnabled;
    }

    public ConceptListResponse conceptList() {
        var published = publishedModels.all();
        var active = ontologyRuntime.active();
        boolean checkEnabled = ontologyRuntime.conceptCheckEnabled();
        var counts = new LinkedHashMap<String, Integer>();
        var refsByConcept = new LinkedHashMap<String, List<ConceptReferences.Reference>>();
        var dangling = new ArrayList<DanglingRef>();
        for (var entry : published.entrySet()) {
            var byConcept = ConceptReferences.byConcept(entry.getValue());
            for (var e : byConcept.entrySet()) {
                counts.merge(e.getKey(), e.getValue().size(), Integer::sum);
                refsByConcept.computeIfAbsent(e.getKey(), k -> new ArrayList<>())
                        .addAll(e.getValue());
            }
            if (checkEnabled) {
                for (var r : ConceptReferences.dangling(
                        entry.getValue(), active.concepts())) {
                    dangling.add(new DanglingRef(entry.getKey(),
                            r.dataset(), r.field(), r.concept()));
                }
            }
        }

        List<ConceptView> views = new ArrayList<>();
        for (var c : active.conceptInfos()) {
            var refs = refsByConcept.getOrDefault(c.concept(), List.of())
                    .stream()
                    .map(ConceptReferences.Reference::name)
                    .toList();
            views.add(new ConceptView(
                    c.concept(),
                    c.type(),
                    List.copyOf(c.parents()),
                    List.copyOf(c.children()),
                    List.copyOf(c.requires()),
                    counts.getOrDefault(c.concept(), 0),
                    refs));
        }
        return new ConceptListResponse(
                active.name(),
                active.concepts().isEmpty(),
                views,
                dangling.size(),
                dangling);
    }
}
