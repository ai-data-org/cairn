package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.ontology.OntologyDocumentTree;
import com.liusongbo.cairn.spec.ossie.ConceptReferences;
import com.liusongbo.cairn.web.http.RequestValidationException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.web.entity.CairnOntology;
import com.liusongbo.cairn.web.mapper.CairnOntologyMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import com.liusongbo.cairn.web.util.OntologyDocuments;
import com.liusongbo.cairn.web.entity.CairnModelVersion.Status;
import com.liusongbo.cairn.web.entity.CairnOntologyVersion;
import com.liusongbo.cairn.web.util.AdminSupport;
import com.liusongbo.cairn.web.dto.CreateOntologyRequest;
import com.liusongbo.cairn.web.dto.OntologyStructureRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Optional;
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

    private final CairnOntologyMapper ontologies;
    private final CairnOntologyVersionMapper versions;
    private final OntologyRuntime ontologyRuntime;
    private final PublishedModels publishedModels;

    public OntologyService(CairnOntologyMapper ontologies, CairnOntologyVersionMapper versions,
                           OntologyRuntime ontologyRuntime, PublishedModels publishedModels) {
        this.ontologies = ontologies;
        this.versions = versions;
        this.ontologyRuntime = ontologyRuntime;
        this.publishedModels = publishedModels;
    }

    public Map<String, Object> listOntologies() {
        var active = ontologyRuntime.conceptCheckEnabled()
                ? latestPublished().orElse(null) : null;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeOntologyId", active == null ? null : active.getId());
        out.put("activeOntologyName", active == null ? null : active.getName());
        var stats = statsByOntologyId();
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var o : listAllOntologies()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", o.getId());
            n.put("name", o.getName());
            n.put("description", o.getDescription());
            var pub = published(o.getId());
            n.put("published", pub.isPresent());
            pub.ifPresent(v -> {
                n.put("publishedVersion", v.getVersionNo());
                n.put("publishedVersionId", v.getId());
            });
            n.put("active", active != null && active.getId().equals(o.getId()));
            var st = stats.get(o.getId());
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

    @Transactional
    public Map<String, Object> createOntology(CreateOntologyRequest req) {
        String name = AdminSupport.requireText(req.name(), "name");
        String description = req.description();
        long id = createOntology(name, description);
        String by = CairnIamSupport.actorOr(req.by(), "anonymous");
        String initial = "name: " + name + "\n"
                + (description == null ? "" : "description: "
                        + AdminSupport.yamlScalar(description) + "\n")
                + "ontology: []\n";
        long draftId = createDraft(id, initial, by).getId();
        return AdminSupport.map("id", id, "name", name, "draftId", draftId);
    }

    public Map<String, Object> deleteOntology(String name) {
        var summary = findByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体不存在：" + name));
        Long activeId = ontologyRuntime.conceptCheckEnabled()
                ? latestPublished().map(CairnOntology::getId).orElse(null)
                : null;
        try {
            delete(summary.getId(), activeId);
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(409, "cannot_delete", e.getMessage());
        }
        log.info("本体已废弃：{}", name);
        return AdminSupport.map("status", "deleted", "name", name);
    }

    public Map<String, Object> listOntologyVersions(String name) {
        var o = findByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体不存在：" + name));
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var v : listVersions(o.getId())) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", v.getId());
            n.put("versionNo", v.getVersionNo());
            n.put("status", v.getStatus().name());
            n.put("rev", v.getRev());
            n.put("createdBy", v.getCreatedBy());
            n.put("updatedBy", v.getUpdatedBy());
            arr.add(n);
        }
        return AdminSupport.map("ontologyId", o.getId(),
                "ontologyName", o.getName(), "versions", arr);
    }

    public Map<String, Object> createOntologyDraft(String name, String doc, String by)
            {
        var o = findByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体不存在：" + name));
        AdminSupport.requireText(doc, "doc");
        var v = createDraft(o.getId(), doc,
                CairnIamSupport.actorOr(by, "anonymous"));
        return ontologyVersionBody(v);
    }

    public Map<String, Object> getOntologyVersion(long id) {
        var v = versionById(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体版本不存在"));
        return ontologyVersionBody(v);
    }

    public Map<String, Object> updateOntologyDraft(long id, UpdateDraftRequest req)
            {
        int rev = req.rev() == null ? Integer.MIN_VALUE : req.rev();
        String doc = AdminSupport.requireText(req.doc(), "doc");
        var v = updateDraft(id, doc, rev,
                CairnIamSupport.actorOr(req.by(), "anonymous"));
        return ontologyVersionBody(v);
    }

    public Map<String, Object> structureGet(long id) {
        var v = versionById(id).orElseThrow(() ->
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
        var v = versionById(id).orElseThrow(() ->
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
        var v = versionById(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "本体版本不存在"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", ontologyRuntime.conceptCheckEnabled());
        if (!ontologyRuntime.conceptCheckEnabled()) {
            out.put("reason", "本体能力还没启用（还没有已发布的本体），"
                    + "概念归属不会被校验，这次发布也不会有悬空引用。");
            return out;
        }
        try {
            var parsed = OntologyDocuments.validate(v.getDoc());
            var impact = ConceptReferences.impactOnPublish(
                    publishedModels.all(), parsed.concepts());
            out.putAll(AdminSupport.impactBody(impact));
        } catch (RuntimeException e) {
            out.put("available", false);
            out.put("reason", "本体文档无法解析，无法分析影响面：" + e.getMessage());
        }
        return out;
    }

    @Transactional
    public Map<String, Object> publish(long id, PublishRequest req) {
        String by = req == null ? CairnIamSupport.actorOr(null, "anonymous") : CairnIamSupport.actorOr(req.by(), "anonymous");
        publishVersion(id, by);
        var v = versionById(id).orElseThrow();

        var impact = new LinkedHashMap<String, List<ConceptReferences.Reference>>();
        try {
            var parsed = OntologyDocuments.validate(v.getDoc());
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

    // ────────────────────────────────────────────────────────
    // 持久化（Mapper 直连）
    // ────────────────────────────────────────────────────────

    private record OntologyStats(long versionCount, long draftCount,
                                 Instant lastPublishedAt, String lastUpdatedBy,
                                 long conceptCount) {
    }

    private List<CairnOntology> listAllOntologies() {
        return ontologies.selectList(new LambdaQueryWrapper<CairnOntology>()
                .isNull(CairnOntology::getDeletedAt)
                .orderByAsc(CairnOntology::getName));
    }

    private Optional<CairnOntology> findByName(String name) {
        return Optional.ofNullable(ontologies.selectOne(new LambdaQueryWrapper<CairnOntology>()
                .eq(CairnOntology::getName, name)
                .isNull(CairnOntology::getDeletedAt)));
    }

    private long createOntology(String name, String description) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            throw new IllegalArgumentException(
                    "本体名必须以字母开头，只含字母数字下划线短横，最长 64");
        }
        if (ontologies.selectCount(new LambdaQueryWrapper<CairnOntology>()
                .eq(CairnOntology::getName, name)) > 0) {
            throw new IllegalArgumentException("本体「" + name + "」已存在");
        }
        CairnOntology o = new CairnOntology();
        o.setName(name);
        o.setDescription(description);
        o.setCreatedAt(Instant.now());
        ontologies.insert(o);
        return o.getId();
    }

    private Map<Long, OntologyStats> statsByOntologyId() {
        Map<Long, OntologyStats> out = new HashMap<>();
        for (var o : listAllOntologies()) {
            out.put(o.getId(), new OntologyStats(0, 0, null, null, 0));
        }
        List<CairnOntologyVersion> allVersions = versions.selectList(
                new LambdaQueryWrapper<CairnOntologyVersion>());
        Map<Long, long[]> counts = new HashMap<>();
        Map<Long, Instant> lastPublished = new HashMap<>();
        Map<Long, Instant> lastUpdated = new HashMap<>();
        Map<Long, String> lastUpdatedBy = new HashMap<>();
        Map<Long, String> publishedDoc = new HashMap<>();
        for (var v : allVersions) {
            long id = v.getOntologyId();
            long[] c = counts.computeIfAbsent(id, k -> new long[2]);
            c[0]++;
            if (v.getStatus() == Status.DRAFT) {
                c[1]++;
            }
            if (v.getPublishedAt() != null) {
                Instant cur = lastPublished.get(id);
                if (cur == null || v.getPublishedAt().isAfter(cur)) {
                    lastPublished.put(id, v.getPublishedAt());
                }
            }
            if (v.getStatus() == Status.PUBLISHED) {
                publishedDoc.put(id, v.getDoc());
            }
            Instant u = v.getUpdatedAt();
            Instant prev = lastUpdated.get(id);
            if (u != null && (prev == null || u.isAfter(prev))) {
                lastUpdated.put(id, u);
                lastUpdatedBy.put(id, v.getUpdatedBy());
            }
        }
        for (var e : counts.entrySet()) {
            long id = e.getKey();
            if (!out.containsKey(id)) {
                continue;
            }
            long concepts = 0;
            String doc = publishedDoc.get(id);
            if (doc != null) {
                try {
                    concepts = OntologyDocuments.validate(doc).concepts().size();
                } catch (RuntimeException ignored) {
                    // 解析不了就当 0 —— 列表页不该因为一份坏文档整页报错
                }
            }
            out.put(id, new OntologyStats(
                    e.getValue()[0], e.getValue()[1],
                    lastPublished.get(id), lastUpdatedBy.get(id), concepts));
        }
        return out;
    }

    /**
     * 最近发布的本体 —— 生效的那一个。规则见 ADR-0020：
     * 按 published_at 降序，同一时刻按名字升序，保证运行时发布与重启后选择一致。
     */
    private Optional<CairnOntology> latestPublished() {
        List<CairnOntology> all = listAllOntologies();
        record Candidate(CairnOntology ontology, Instant publishedAt) {
        }
        Candidate best = null;
        for (var o : all) {
            var pub = published(o.getId());
            if (pub.isEmpty()) {
                continue;
            }
            Instant at = pub.get().getPublishedAt();
            if (best == null
                    || (at != null && (best.publishedAt() == null || at.isAfter(best.publishedAt())))
                    || (at != null && best.publishedAt() != null && at.equals(best.publishedAt())
                        && o.getName().compareTo(best.ontology().getName()) < 0)) {
                best = new Candidate(o, at);
            }
        }
        return best == null ? Optional.empty() : Optional.of(best.ontology());
    }

    private List<CairnOntologyVersion> listVersions(long ontologyId) {
        return versions.selectList(new LambdaQueryWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getOntologyId, ontologyId)
                .orderByDesc(CairnOntologyVersion::getVersionNo));
    }

    private Optional<CairnOntologyVersion> published(long ontologyId) {
        return Optional.ofNullable(versions.selectPublishedByOntologyId(ontologyId));
    }

    private Optional<CairnOntologyVersion> versionById(long id) {
        return Optional.ofNullable(versions.selectById(id));
    }

    private CairnOntologyVersion createDraft(long ontologyId, String doc, String by) {
        OntologyDocuments.validate(doc);
        int next = versions.selectMaxVersionNo(ontologyId) + 1;
        Instant now = Instant.now();
        CairnOntologyVersion v = new CairnOntologyVersion();
        v.setOntologyId(ontologyId);
        v.setVersionNo(next);
        v.setStatus(Status.DRAFT);
        v.setDoc(doc);
        v.setRev(1);
        v.setCreatedBy(by);
        v.setCreatedAt(now);
        v.setUpdatedBy(by);
        v.setUpdatedAt(now);
        versions.insert(v);
        return versions.selectById(v.getId());
    }

    private CairnOntologyVersion updateDraft(long versionId, String doc, int expectedRev, String by) {
        OntologyDocuments.validate(doc);
        CairnOntologyVersion cur = versions.selectById(versionId);
        if (cur == null) {
            throw new IllegalArgumentException("本体版本不存在：" + versionId);
        }
        if (cur.getStatus() != Status.DRAFT) {
            throw new IllegalStateException(
                    "只有草稿能改。这个版本是 " + cur.getStatus() + " —— 已发布的版本不可变");
        }
        int currentRev = cur.getRev() == null ? 0 : cur.getRev();
        if (currentRev != expectedRev) {
            throw OptimisticLockConflictException.version(versionId, expectedRev, currentRev);
        }
        int n = versions.update(null, new LambdaUpdateWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getId, versionId)
                .eq(CairnOntologyVersion::getRev, expectedRev)
                .set(CairnOntologyVersion::getDoc, doc)
                .set(CairnOntologyVersion::getRev, expectedRev + 1)
                .set(CairnOntologyVersion::getUpdatedBy, by)
                .set(CairnOntologyVersion::getUpdatedAt, Instant.now()));
        if (n == 0) {
            throw OptimisticLockConflictException.version(versionId, expectedRev, -1);
        }
        return versions.selectById(versionId);
    }

    private void delete(long ontologyId, Long activeOntologyId) {
        if (activeOntologyId != null && activeOntologyId == ontologyId) {
            throw new IllegalArgumentException(
                    "这个本体正在生效，不能删除 —— 删掉会让按概念筛选静默不展开子类型。"
                            + "请先发布另一个本体顶替它。");
        }
        int n = ontologies.update(null, new LambdaUpdateWrapper<CairnOntology>()
                .eq(CairnOntology::getId, ontologyId)
                .isNull(CairnOntology::getDeletedAt)
                .set(CairnOntology::getDeletedAt, Instant.now()));
        if (n == 0) {
            throw new IllegalArgumentException("本体不存在或已废弃：" + ontologyId);
        }
    }

    private void publishVersion(long versionId, String by) {
        CairnOntologyVersion v = versions.selectById(versionId);
        if (v == null) {
            throw new IllegalArgumentException("本体版本不存在：" + versionId);
        }
        OntologyDocuments.validate(v.getDoc());
        Instant now = Instant.now();
        versions.update(null, new LambdaUpdateWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getOntologyId, v.getOntologyId())
                .eq(CairnOntologyVersion::getStatus, Status.PUBLISHED)
                .set(CairnOntologyVersion::getStatus, Status.ARCHIVED)
                .set(CairnOntologyVersion::getUpdatedAt, now));
        versions.update(null, new LambdaUpdateWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getId, versionId)
                .set(CairnOntologyVersion::getStatus, Status.PUBLISHED)
                .set(CairnOntologyVersion::getPublishedBy, by)
                .set(CairnOntologyVersion::getPublishedAt, now)
                .set(CairnOntologyVersion::getUpdatedAt, now));
    }

}
