package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.ontology.OntologyDocumentTree;
import com.liusongbo.cairn.spec.ossie.ConceptReferences;
import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.config.CairnOntologyRepository;
import com.liusongbo.cairn.web.config.OntologyDocuments;
import com.liusongbo.cairn.web.entity.CairnModelVersion.Status;
import com.liusongbo.cairn.web.entity.CairnOntologyVersion;
import com.liusongbo.cairn.web.support.AdminSupport;
import com.liusongbo.cairn.web.dto.CreateOntologyRequest;
import com.liusongbo.cairn.web.dto.OntologyStructureRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本体相关的业务（本体 CRUD、版本、结构、影响面、发布）。
 */
@Service
public class OntologyService {

    private static final Logger log = LoggerFactory.getLogger(OntologyService.class);

    private final CairnOntologyRepository ontologies;
    private final OntologyRuntime ontologyRuntime;
    private final PublishedModels publishedModels;

    public OntologyService(CairnOntologyRepository ontologies, OntologyRuntime ontologyRuntime,
                           PublishedModels publishedModels) {
        this.ontologies = ontologies;
        this.ontologyRuntime = ontologyRuntime;
        this.publishedModels = publishedModels;
    }

    public Map<String, Object> listOntologies() {
        var store = ontologies;
        var active = ontologyRuntime.conceptCheckEnabled()
                ? store.latestPublished().orElse(null) : null;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeOntologyId", active == null ? null : active.id());
        out.put("activeOntologyName", active == null ? null : active.name());
        var stats = store.statsByOntologyId();
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var o : store.list()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", o.id());
            n.put("name", o.name());
            n.put("description", o.description());
            var pub = store.published(o.id());
            n.put("published", pub.isPresent());
            pub.ifPresent(v -> {
                n.put("publishedVersion", v.getVersionNo());
                n.put("publishedVersionId", v.getId());
            });
            n.put("active", active != null && active.id() == o.id());
            var st = stats.get(o.id());
            n.put("versionCount", st == null ? 0 : st.versionCount());
            n.put("draftCount", st == null ? 0 : st.draftCount());
            if (st != null && st.lastPublishedAt() != null) {
                n.put("lastPublishedAt", st.lastPublishedAt().toString());
            }
            if (st != null && st.lastUpdatedBy() != null) {
                n.put("lastUpdatedBy", st.lastUpdatedBy());
            }
            n.put("conceptCount", st == null ? 0 : st.conceptCount());
            arr.add(n);
        }
        out.put("ontologies", arr);
        return out;
    }

    public Map<String, Object> createOntology(CreateOntologyRequest req) {
        String name = AdminSupport.requireText(req.name(), "name");
        String description = req.description();
        long id = ontologies.create(name, description);
        String by = AdminSupport.textOr(req.by(), "anonymous");
        String initial = "name: " + name + "\n"
                + (description == null ? "" : "description: "
                        + AdminSupport.yamlScalar(description) + "\n")
                + "ontology: []\n";
        long draftId = ontologies.createDraft(id, initial, by).getId();
        return AdminSupport.map("id", id, "name", name, "draftId", draftId);
    }

    public Map<String, Object> deleteOntology(String name) {
        var store = ontologies;
        var summary = store.findByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体不存在：" + name));
        Long activeId = ontologyRuntime.conceptCheckEnabled()
                ? store.latestPublished()
                    .map(CairnOntologyRepository.OntologySummary::id).orElse(null)
                : null;
        try {
            store.delete(summary.id(), activeId);
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(409, "cannot_delete", e.getMessage());
        }
        log.info("本体已废弃：{}", name);
        return AdminSupport.map("status", "deleted", "name", name);
    }

    public Map<String, Object> listOntologyVersions(String name) {
        var o = ontologies.findByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体不存在：" + name));
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var v : ontologies.versions(o.id())) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", v.getId());
            n.put("versionNo", v.getVersionNo());
            n.put("status", v.getStatus().name());
            n.put("rev", v.getRev());
            n.put("createdBy", v.getCreatedBy());
            n.put("updatedBy", v.getUpdatedBy());
            arr.add(n);
        }
        return AdminSupport.map("ontologyId", o.id(),
                "ontologyName", o.name(), "versions", arr);
    }

    public Map<String, Object> createOntologyDraft(String name, String doc, String by)
            {
        var o = ontologies.findByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体不存在：" + name));
        AdminSupport.requireText(doc, "doc");
        var v = ontologies.createDraft(o.id(), doc,
                AdminSupport.textOr(by, "anonymous"));
        return ontologyVersionBody(v);
    }

    public Map<String, Object> getOntologyVersion(long id) {
        var v = ontologies.versionById(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体版本不存在"));
        return ontologyVersionBody(v);
    }

    public Map<String, Object> updateOntologyDraft(long id, UpdateDraftRequest req)
            {
        int rev = req.rev() == null ? Integer.MIN_VALUE : req.rev();
        String doc = AdminSupport.requireText(req.doc(), "doc");
        var v = ontologies.updateDraft(id, doc, rev,
                AdminSupport.textOr(req.by(), "anonymous"));
        return ontologyVersionBody(v);
    }

    public Map<String, Object> structureGet(long id) {
        var v = ontologies.versionById(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体版本不存在"));
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            var tree = OntologyDocumentTree.parse(v.getDoc());
            List<Map<String, Object>> concepts = new ArrayList<>();
            for (var c : OntologyDocumentTree.concepts(tree)) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("concept", c.concept());
                n.put("type", c.type());
                if (c.description() != null) {
                    n.put("description", c.description());
                }
                n.put("extends", c.extends_());
                n.put("requires", c.requires());
                concepts.add(n);
            }
            out.put("concepts", concepts);
            out.put("rev", v.getRev());
            out.put("status", v.getStatus().name());
            out.put("unsupported", collectUnsupportedKeys(tree));
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_doc",
                    "这份文档无法用表单编辑：" + e.getMessage()
                            + "。请切到 YAML 模式修正后再回来。");
        }
        return out;
    }

    public Map<String, Object> structurePost(long id, OntologyStructureRequest req)
            {
        var v = ontologies.versionById(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体版本不存在"));
        if (v.getStatus() != Status.DRAFT) {
            throw new RequestValidationException(409, "not_draft",
                    "已发布的版本不可修改 —— 请新建一个草稿。");
        }
        int rev = req.rev() == null ? Integer.MIN_VALUE : req.rev();
        if (rev != v.getRev()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("expectedRev", rev);
            details.put("actualRev", v.getRev());
            throw new RequestValidationException(409, "conflict",
                    "版本已被他人修改（期望 rev=" + rev + "，实际 rev=" + v.getRev()
                            + "）。请刷新后重试。", details);
        }
        if (req.concepts() == null) {
            throw new RequestValidationException(400, "bad_request", "concepts 必须是数组");
        }
        List<OntologyDocumentTree.ConceptView> concepts = new ArrayList<>();
        for (var c : req.concepts()) {
            AdminSupport.requireText(c.concept(), "concept");
            concepts.add(OntologyDocumentTree.ConceptView.of(
                    c.concept(), c.type(),
                    c.extends_() == null ? List.of() : c.extends_(),
                    c.description()));
        }

        String newDoc;
        try {
            var tree = OntologyDocumentTree.parse(v.getDoc());
            newDoc = OntologyDocumentTree.write(
                    OntologyDocumentTree.replaceConcepts(tree, concepts));
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_structure", e.getMessage());
        }

        String problem = null;
        try {
            OntologyDocuments.validate(newDoc);
        } catch (IllegalArgumentException e) {
            problem = e.getMessage();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("doc", newDoc);
        out.put("rev", v.getRev());
        if (problem == null) {
            out.put("note", "已生成新文档，尚未保存 —— 请检查后点保存");
        } else {
            out.put("problem", problem);
            out.put("note", "已生成新文档，但它现在还**不能保存** —— "
                    + "下面的问题修好之前，保存会被拒绝。");
        }
        return out;
    }

    private static List<String> collectUnsupportedKeys(JsonNode tree) {
        Set<String> known = Set.of("name", "description", "ontology");
        Set<String> out = new LinkedHashSet<>();
        tree.propertyNames().forEach(f -> {
            if (!known.contains(f)) {
                out.add(f);
            }
        });
        JsonNode concepts = tree.get("ontology");
        if (concepts != null && concepts.isArray()) {
            Set<String> knownConcept = Set.of(
                    "concept", "type", "extends", "requires", "description");
            for (JsonNode c : concepts) {
                c.propertyNames().forEach(f -> {
                    if (!knownConcept.contains(f)) {
                        out.add("ontology[].concept." + f);
                    }
                });
            }
        }
        return new ArrayList<>(out);
    }

    public Map<String, Object> impact(long id) {
        var v = ontologies.versionById(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体版本不存在"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", ontologyRuntime.conceptCheckEnabled());
        if (!ontologyRuntime.conceptCheckEnabled()) {
            out.put("reason", "本体能力还没启用（还没有已发布的本体），"
                    + "概念归属不会被校验，这次发布也不会有悬空引用。");
            return out;
        }
        try {
            var parsed = OntologyDocuments.toOntology(v.getDoc());
            var impact = ConceptReferences.impactOnPublish(
                    publishedModels.all(), parsed.concepts());
            out.putAll(AdminSupport.impactBody(impact));
        } catch (RuntimeException e) {
            out.put("available", false);
            out.put("reason", "本体文档无法解析，无法分析影响面：" + e.getMessage());
        }
        return out;
    }

    public Map<String, Object> publish(long id, PublishRequest req) {
        String by = req == null ? "anonymous" : AdminSupport.textOr(req.by(), "anonymous");
        ontologies.publish(id, by);
        var v = ontologies.versionById(id).orElseThrow();

        var impact = new LinkedHashMap<String, List<ConceptReferences.Reference>>();
        try {
            var parsed = OntologyDocuments.toOntology(v.getDoc());
            if (ontologyRuntime.conceptCheckEnabled()) {
                impact.putAll(ConceptReferences.impactOnPublish(
                        publishedModels.all(), parsed.concepts()));
            }
            ontologyRuntime.setActive(parsed, true);

            if (impact.isEmpty()) {
                log.info("本体已生效：v{}（{} 个概念，{} 个有子类型），没有已发布模型受影响",
                        v.getVersionNo(), parsed.concepts().size(),
                        parsed.conceptsWithChildren());
            } else {
                int fields = impact.values().stream()
                        .mapToInt(List::size).sum();
                log.warn("本体已生效：v{}，但 **{} 个已发布模型共 {} 个字段**变成了悬空引用 —— "
                                + "按这些概念筛选将不再展开子类型，但查询不会报错。涉及模型：{}",
                        v.getVersionNo(), impact.size(), fields, impact.keySet());
            }
            ontologyRuntime.activatePublished(parsed);
        } catch (RuntimeException e) {
            log.error("本体发布后解析失败：{}", e.getMessage(), e);
            throw new RequestValidationException(500, "bad_ontology",
                    "本体已存库，但生效时解析失败：" + e.getMessage());
        }

        Map<String, Object> out = ontologyVersionBody(v);
        out.putAll(AdminSupport.impactBody(impact));
        return out;
    }

    public static Map<String, Object> ontologyVersionBody(CairnOntologyVersion v) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", v.getId());
        o.put("ontologyId", v.getOntologyId());
        o.put("versionNo", v.getVersionNo());
        o.put("status", v.getStatus().name());
        o.put("rev", v.getRev());
        o.put("createdBy", v.getCreatedBy());
        o.put("updatedBy", v.getUpdatedBy());
        o.put("doc", v.getDoc());
        return o;
    }
}
