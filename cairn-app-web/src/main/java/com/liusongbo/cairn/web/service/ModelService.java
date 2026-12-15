package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ConceptReferences;
import com.liusongbo.cairn.spec.ossie.ModelDocumentTree;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.tool.CrossModelLineage;
import com.liusongbo.cairn.spec.tool.Lineage;
import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.config.AuditSamples;
import com.liusongbo.cairn.web.config.ClosureTableCheck;
import com.liusongbo.cairn.web.config.ConceptEditor;
import com.liusongbo.cairn.web.config.ImpactAnalysis;
import com.liusongbo.cairn.web.config.ModelStore;
import com.liusongbo.cairn.web.config.ModelVersion;
import com.liusongbo.cairn.web.config.TableExistenceCheck;
import com.liusongbo.cairn.web.dto.CreateModelResponse;
import com.liusongbo.cairn.web.dto.DeleteModelResponse;
import com.liusongbo.cairn.web.dto.EditConceptsRequest;
import com.liusongbo.cairn.web.dto.ModelListResponse;
import com.liusongbo.cairn.web.dto.ModelStructureRequest;
import com.liusongbo.cairn.web.dto.ModelSummaryView;
import com.liusongbo.cairn.web.dto.ModelTotals;
import com.liusongbo.cairn.web.dto.ModelVersionView;
import com.liusongbo.cairn.web.dto.PreviewRequest;
import com.liusongbo.cairn.web.dto.PublishRequest;
import com.liusongbo.cairn.web.dto.UpdateDraftRequest;
import com.liusongbo.cairn.web.dto.VersionListResponse;
import com.liusongbo.cairn.web.config.AuditReadConnection;
import com.liusongbo.cairn.web.dto.VersionSummary;
import com.liusongbo.cairn.web.support.AdminSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * 模型与版本相关的业务（模型、草稿、发布、体检、预览、影响面、结构、血缘、跨模型血缘）。
 */
@Service
public class ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelService.class);

    private final ModelStore store;
    private final OntologyRuntime ontologyRuntime;
    private final PublishedModels publishedModels;
    private final BusinessDataSource businessDataSource;
    private final AuditReadConnection auditConn;
    private final String defaultDialect;

    public ModelService(ModelStore store, OntologyRuntime ontologyRuntime,
                        PublishedModels publishedModels, BusinessDataSource businessDataSource,
                        AuditReadConnection auditConn,
                        @org.springframework.beans.factory.annotation.Value(
                                "${cairn.admin-dialect:postgresql}") String defaultDialect) {
        this.store = store;
        this.ontologyRuntime = ontologyRuntime;
        this.publishedModels = publishedModels;
        this.businessDataSource = businessDataSource;
        this.auditConn = auditConn;
        this.defaultDialect = defaultDialect;
    }

    private String metaDefaultDialect() {
        return defaultDialect;
    }

    // ────────────────────────────────────────────────────────
    // 模型列表 / 新建 / 删除
    // ────────────────────────────────────────────────────────

    public ModelListResponse listModels(String q, String status, Integer pageParam, Integer sizeParam)
            throws SQLException {
        var stats = store.statsByModelId();
        var all = store.listModels();

        int totalPublished = 0;
        int totalUnpublished = 0;
        int totalPending = 0;
        for (var m : all) {
            var st = stats.getOrDefault(m.id(), ModelStore.ModelStats.empty());
            boolean pub = store.published(m.id()).isPresent();
            if (pub) {
                totalPublished++;
            } else {
                totalUnpublished++;
            }
            if (st.draftCount() > 0) {
                totalPending++;
            }
        }

        var filtered = new ArrayList<ModelStore.ModelSummary>();
        for (var m : all) {
            var st = stats.getOrDefault(m.id(), ModelStore.ModelStats.empty());
            boolean pub = store.published(m.id()).isPresent();
            if (q != null && !q.isBlank()) {
                String k = q.trim().toLowerCase(Locale.ROOT);
                boolean hit = m.name().toLowerCase(Locale.ROOT).contains(k)
                        || (m.description() != null
                            && m.description().toLowerCase(Locale.ROOT).contains(k));
                if (!hit) {
                    continue;
                }
            }
            if (status != null && !status.isBlank()) {
                boolean keep = switch (status) {
                    case "published" -> pub;
                    case "unpublished" -> !pub;
                    case "pending" -> st.draftCount() > 0;
                    default -> true;
                };
                if (!keep) {
                    continue;
                }
            }
            filtered.add(m);
        }

        int page = pageParam == null ? 0 : pageParam;
        int size = sizeParam == null ? 0 : sizeParam;
        List<ModelStore.ModelSummary> shown = filtered;
        Integer respPage = null;
        Integer respSize = null;
        if (page > 0 && size > 0) {
            int from = Math.min((page - 1) * size, filtered.size());
            int to = Math.min(from + size, filtered.size());
            shown = filtered.subList(from, to);
            respPage = page;
            respSize = size;
        }

        List<ModelSummaryView> views = new ArrayList<>();
        for (var m : shown) {
            var pub = store.published(m.id());
            var st = stats.getOrDefault(m.id(), ModelStore.ModelStats.empty());
            views.add(new ModelSummaryView(
                    m.id(), m.name(), m.description(),
                    pub.isPresent(),
                    pub.map(ModelVersion::versionNo).orElse(null),
                    pub.map(ModelVersion::id).orElse(null),
                    st.versionCount(), st.draftCount(),
                    st.lastPublishedAt() == null
                            ? null : st.lastPublishedAt().toInstant().toString(),
                    st.lastUpdatedBy()));
        }
        return new ModelListResponse(
                views, filtered.size(), all.size(), respPage, respSize,
                new ModelTotals(totalPublished, totalUnpublished, totalPending));
    }

    public CreateModelResponse createModel(String name, String description, String by)
            throws SQLException {
        AdminSupport.requireText(name, "name");
        AdminSupport.requireText(description, "description");
        long id = store.createModel(name, description);

        String actor = AdminSupport.textOr(by, "anonymous");
        String initial = "version: \"0.3.0.dev0\"\n"
                + "name: " + name + "\n"
                + "description: " + AdminSupport.yamlScalar(description) + "\n"
                + "datasets:\n"
                + "  - name: placeholder\n"
                + "    source: your_schema.your_table\n"
                + "    primary_key: [id]\n"
                + "    fields:\n"
                + "      - name: id\n"
                + "        expression: {sql: id}\n";
        long draftId = store.createDraft(id, initial, actor).id();
        return new CreateModelResponse(id, name, draftId);
    }

    public DeleteModelResponse deleteModel(String name) throws SQLException {
        var model = store.findModelByName(name).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "模型不存在：" + name));
        boolean published = store.published(model.id()).isPresent();
        try {
            store.delete(model.id());
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(409, "cannot_delete", e.getMessage());
        }
        log.info("模型已废弃：{}{}", name, published ? "（曾被发布，/query 将返回 409）" : "");
        String note = published
                ? "这个模型曾被发布。所有用它查询的请求现在会收到 409 model_not_published。"
                    + "发布历史仍保留在数据库里。"
                : null;
        return new DeleteModelResponse("deleted", name, published, note);
    }

    // ────────────────────────────────────────────────────────
    // 版本
    // ────────────────────────────────────────────────────────

    public VersionListResponse listVersions(String modelName) throws SQLException {
        var model = store.findModelByName(modelName).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "模型不存在：" + modelName));
        List<VersionSummary> out = new ArrayList<>();
        for (var v : store.listVersions(model.id())) {
            out.add(new VersionSummary(
                    v.id(), v.versionNo(), v.status().name(), v.rev(),
                    v.createdBy(), v.updatedBy()));
        }
        return new VersionListResponse(model.id(), model.name(), out);
    }

    public ModelVersionView createDraft(String modelName, String doc, String by)
            throws SQLException {
        var model = store.findModelByName(modelName).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "模型不存在：" + modelName));
        AdminSupport.requireText(doc, "doc");
        var v = store.createDraft(model.id(), doc, AdminSupport.textOr(by, "anonymous"));
        return versionView(v);
    }

    public ModelVersionView getVersion(long id) throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        return versionView(v);
    }

    public ModelVersionView updateDraft(long id, UpdateDraftRequest req) throws SQLException {
        String doc = AdminSupport.requireText(req.doc(), "doc");
        int rev = req.rev() == null ? Integer.MIN_VALUE : req.rev();
        var v = store.updateDraft(id, doc, rev,
                AdminSupport.textOr(req.by(), "anonymous"));
        return versionView(v);
    }

    private static ModelVersionView versionView(ModelVersion v) {
        return new ModelVersionView(v.id(), v.modelId(), v.versionNo(),
                v.status().name(), v.rev(), v.createdBy(), v.updatedBy(), v.doc());
    }

    public Map<String, Object> publish(long id, PublishRequest req) throws SQLException {
        String by = req == null ? "anonymous" : AdminSupport.textOr(req.by(), "anonymous");
        String note = req == null ? null : req.note();

        var version = store.byId(id).orElseThrow(() ->
                new IllegalArgumentException("版本不存在：" + id));
        var model = ModelStore.validate(version.doc());

        var dangling = !ontologyRuntime.conceptCheckEnabled()
                ? List.<ConceptReferences.Reference>of()
                : ConceptReferences.dangling(model, ontologyRuntime.active().concepts());
        if (!dangling.isEmpty()) {
            List<Map<String, Object>> fields = new ArrayList<>();
            for (var r : dangling) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("field", r.name());
                n.put("concept", model.datasets().get(r.dataset())
                        .field(r.field()).concept());
                fields.add(n);
            }
            Map<String, Object> hint = new LinkedHashMap<>();
            hint.put("fix", "先在「本体」里定义这些概念并发布，或把字段的归属"
                    + "改成本体中已有的概念。");
            hint.put("bypass", "确实要发布，请先修好概念归属；这不能绕过 —— "
                    + "绕过等于发布一个会静默出错的模型。");
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("fields", fields);
            details.put("hint", hint);
            throw new RequestValidationException(422, "dangling_concept",
                    "模型里有字段挂在生效本体中不存在的概念上。"
                            + "发布出去后，按这些概念筛选不会展开子类型 —— "
                            + "查询照常返回，但结果是「只筛了这一个值」，不是整棵子树。",
                    details);
        }

        var tableCheck = businessDataSource.checkTables(model);
        if (!tableCheck.ok()) {
            List<Map<String, Object>> missing = new ArrayList<>();
            for (var m : tableCheck.missing()) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("dataset", m.dataset());
                n.put("source", m.source());
                missing.add(n);
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("missing", missing);
            details.put("fix", "检查 source 是否拼错、库/schema 名是否正确，"
                    + "或者迁移是否还没在业务库执行。");
            details.put("checkedAgainst", "CAIRN_JDBC_URL 指向的那个库");
            throw new RequestValidationException(422, "missing_table",
                    "模型里有表在业务库里不存在。发布出去后，"
                            + "任何用到它的查询都会在执行时失败（报 table doesn't exist）。",
                    details);
        }

        var closureCheck = businessDataSource.checkClosureTables(model);
        if (!closureCheck.ok()) {
            List<Map<String, Object>> problems = new ArrayList<>();
            for (var p : closureCheck.problems()) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("relationship", p.relationship());
                n.put("kind", p.kind().name());
                n.put("detail", p.detail());
                n.put("fix", p.fix());
                problems.add(n);
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("problems", problems);
            details.put("fix", "重跑闭包表刷新作业；确认每个节点都有自反行。"
                    + "或者去掉关系上的 closure 声明，改走递归。");
            throw new RequestValidationException(422, "closure_table_broken",
                    "层级关系声明的闭包表不完整。发布出去后，"
                            + "按层级筛选会返回偏小的数字 —— 不报错，只是漏掉一部分。",
                    details);
        }

        Map<String, Object> checkNote;
        if (tableCheck.skipped()) {
            checkNote = AdminSupport.map("skipped", true, "reason", tableCheck.reason());
        } else {
            checkNote = AdminSupport.map("skipped", false,
                    "checkedDatasets", model.datasets().size());
        }

        store.publish(id, by, note);
        var v = store.byId(id).orElseThrow();
        Map<String, Object> resp = AdminSupport.versionMap(v);
        resp.put("tableCheck", checkNote);
        if (model.relationships().stream().noneMatch(r -> r.hasClosure())) {
            resp.put("closureCheck", "none");
        } else if (closureCheck.skipped()) {
            resp.put("closureCheck", AdminSupport.map(
                    "skipped", true, "reason", closureCheck.reason()));
        } else {
            Map<String, Object> cc = new LinkedHashMap<>();
            cc.put("skipped", false);
            cc.put("checkedRelationships", model.relationships().stream()
                    .filter(r -> r.hasClosure()).count());
            cc.put("verified", List.of("table_exists", "reflexive_rows", "node_coverage"));
            cc.put("unverifiable", "闭包是否展开到任意深度。只存直接父子关系的闭包表"
                    + "也能通过上面三项检查，但深层节点会算出偏小的数字 ——"
                    + "刷新作业必须存任意深度的祖孙关系");
            resp.put("closureCheck", cc);
        }
        return resp;
    }

    // ────────────────────────────────────────────────────────
    // 体检 / 预览 / 影响面 / 血缘
    // ────────────────────────────────────────────────────────

    public Map<String, Object> lint(long id) throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            var model = ModelStore.validate(v.doc());
            var findings = publishedModels.lintOf(model);
            out.put("ok", findings.isEmpty());
            List<Map<String, Object>> arr = new ArrayList<>();
            for (ModelLint.Finding f : findings) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("relationship", f.relationship());
                o.put("problem", f.problem());
                AdminSupport.putIfNotNull(o, "suggested", f.suggested());
                arr.add(o);
            }
            out.put("findings", arr);
        } catch (IllegalArgumentException e) {
            out.put("ok", false);
            out.put("loadError", e.getMessage());
        }
        return out;
    }

    public Map<String, Object> preview(long id, PreviewRequest req) throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        List<String> metrics = req.metrics() == null ? List.of() : req.metrics();
        List<String> groupBy = req.groupBy() == null ? List.of() : req.groupBy();
        String dialect = AdminSupport.textOr(req.dialect(), metaDefaultDialect());

        Map<String, Object> out = new LinkedHashMap<>();
        try {
            var model = ModelStore.validate(v.doc());
            var query = new MetricQuery(metrics, groupBy, List.of(),
                    TimeGrain.DAY, null);
            var result = Cairn.compile(model, query, SqlDialect.of(dialect),
                    Policies.open(), Principal.anonymous());
            if (result instanceof CompileResult.Compiled c) {
                out.put("status", "compiled");
                out.put("sql", c.sql());
            } else {
                var r = (CompileResult.Rejected) result;
                out.put("status", "rejected");
                out.put("reason", r.primaryReason().name());
                List<String> diags = new ArrayList<>();
                for (var d : r.diagnostics()) {
                    diags.add(d.message());
                }
                out.put("diagnostics", diags);
            }
        } catch (IllegalArgumentException e) {
            out.put("status", "invalid");
            out.put("message", e.getMessage());
        }
        out.put("draft", true);
        out.put("note", "草稿预览：只有 SQL，不执行、不返回数据（ADR-0010）");
        return out;
    }

    public Map<String, Object> impact(long id, Integer daysParam, Integer limitParam)
            throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        Map<String, Object> out = new LinkedHashMap<>();

        Connection auditConn = this.auditConn.connection();
        if (auditConn == null) {
            out.put("available", false);
            out.put("reason", "服务端没有接审计库，看不了历史查询。"
                    + "请联系运维开启审计后重试，或按「首次发布」处理这套模型。");
            return out;
        }
        int days = daysParam == null ? 7 : daysParam;
        int limit = limitParam == null ? 200 : limitParam;

        try {
            var samples = new AuditSamples(auditConn).recent(days, limit);
            if (samples.isEmpty()) {
                out.put("available", true);
                out.put("days", days);
                out.put("samples", 0);
                out.put("reason", "最近 " + days + " 天没有可回放的历史查询");
                return out;
            }

            var newModel = ModelStore.validate(v.doc());
            SemanticModel oldModel = store.published(v.modelId())
                    .map(pub -> ModelStore.validate(pub.doc()))
                    .orElse(null);

            var report = ImpactAnalysis.analyze(
                    oldModel, newModel, samples, SqlDialect.of(metaDefaultDialect()));

            out.put("available", true);
            out.put("days", days);
            out.put("samples", report.samples());
            out.put("shapes", samples.size());
            out.put("skipped", report.skipped());
            out.put("unchanged", report.unchanged());
            out.put("regressionQueries", report.regressions().stream()
                    .mapToInt(ImpactAnalysis.Change::count).sum());
            out.put("fixQueries", report.fixes().stream()
                    .mapToInt(ImpactAnalysis.Change::count).sum());
            out.put("stale", oldModel == null);

            List<Map<String, Object>> reg = new ArrayList<>();
            for (var c : report.regressions()) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("shape", c.shape());
                o.put("count", c.count());
                o.put("reason", c.reason());
                o.put("detail", c.detail());
                reg.add(o);
            }
            out.put("regressions", reg);
            List<Map<String, Object>> fix = new ArrayList<>();
            for (var c : report.fixes()) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("shape", c.shape());
                o.put("count", c.count());
                fix.add(o);
            }
            out.put("fixes", fix);
        } catch (IllegalArgumentException e) {
            out.put("available", false);
            out.put("reason", "模型无法加载：" + e.getMessage());
        } catch (SQLException e) {
            out.put("available", false);
            out.put("reason", "读取审计失败：" + e.getMessage());
        }
        return out;
    }

    public Map<String, Object> lineage(long id, String oneMetric, String oneField)
            throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        SemanticModel model;
        try {
            model = ModelStore.validate(v.doc());
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_doc",
                    "这份文档解析不了，算不出血缘：" + e.getMessage());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", model.name());
        out.put("versionStatus", v.status().name());

        if (oneMetric != null && !oneMetric.isBlank()) {
            Lineage.Trace t;
            try {
                t = Lineage.lineageOf(model, oneMetric);
            } catch (IllegalArgumentException e) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("available", new TreeSet<>(model.metrics().keySet()));
                throw new RequestValidationException(404, "unknown_metric",
                        e.getMessage(), details);
            }
            out.put("trace", traceJson(t));
            return out;
        }

        if (oneField != null && !oneField.isBlank()) {
            out.put("impact", impactJson(Lineage.impactOfField(model, oneField)));
            return out;
        }

        List<Map<String, Object>> metrics = new ArrayList<>();
        for (var m : model.metrics().values()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("name", m.name());
            n.put("owner", m.owner());
            n.put("expression", m.expression());
            n.put("datatype", m.datatype().name());
            if (m.description() != null) {
                n.put("description", m.description());
            }
            try {
                n.put("trace", traceJson(Lineage.lineageOf(model, m.name())));
            } catch (IllegalArgumentException e) {
                log.warn("指标「{}」血缘算不出来：{}", m.name(), e.getMessage());
            }
            metrics.add(n);
        }
        out.put("metrics", metrics);

        List<Map<String, Object>> datasets = new ArrayList<>();
        for (var ds : model.datasets().values()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("name", ds.name());
            n.put("source", ds.source());
            List<Map<String, Object>> cols = new ArrayList<>();
            for (var f : ds.fields()) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("dataset", ds.name());
                c.put("field", f.name());
                c.put("expression", f.expression());
                c.put("datatype", f.datatype().name());
                c.put("isTime", f.isTime());
                if (f.description() != null) {
                    c.put("description", f.description());
                }
                if (f.concept() != null) {
                    c.put("concept", f.concept());
                }
                c.put("impact", impactJson(
                        Lineage.impactOfField(model, ds.name() + "." + f.name())));
                cols.add(c);
            }
            n.put("columns", cols);
            datasets.add(n);
        }
        out.put("datasets", datasets);

        var g = Lineage.graph(model);
        Map<String, Object> graph = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (var n : g.nodes()) {
            nodes.add(AdminSupport.map("id", n.id(), "layer", n.layer().name(),
                    "label", n.label()));
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        for (var e : g.edges()) {
            edges.add(AdminSupport.map("from", e.from(), "to", e.to(),
                    "kind", e.kind().name()));
        }
        graph.put("nodes", nodes);
        graph.put("edges", edges);
        out.put("graph", graph);

        if (v.status() == ModelVersion.Status.PUBLISHED) {
            try {
                var all = publishedModels.all();
                var report = CrossModelLineage.analyze(all);
                List<Map<String, Object>> outside = new ArrayList<>();
                for (var l : report.links()) {
                    if (l.aModel().equals(model.name())) {
                        addExternal(outside, l, l.aModel(), l.aRefs(), l.bModel(), l.bRefs());
                    } else if (l.bModel().equals(model.name())) {
                        addExternal(outside, l, l.bModel(), l.bRefs(), l.aModel(), l.aRefs());
                    }
                }
                out.put("externalLinks", outside);
            } catch (SQLException e) {
                out.put("externalLinksError",
                        "跨模型血缘暂时算不出来：" + e.getMessage());
            }
        }
        return out;
    }

    private static void addExternal(List<Map<String, Object>> arr, CrossModelLineage.Link l,
                                    String self, List<String> selfRefs,
                                    String other, List<String> otherRefs) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("kind", l.kind().name());
        n.put("key", l.key());
        n.put("otherModel", other);
        n.put("myRefs", selfRefs);
        n.put("otherRefs", otherRefs);
        n.put("weak", l.weak());
        arr.add(n);
    }

    private static Map<String, Object> traceJson(Lineage.Trace t) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("metric", t.metric());
        o.put("datasets", t.datasets());
        o.put("fields", t.fields());
        o.put("physical", t.physical());
        List<Map<String, Object>> cols = new ArrayList<>();
        for (var c : t.columns()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("dataset", c.dataset());
            x.put("field", c.field());
            x.put("expression", c.expression());
            x.put("datatype", c.datatype());
            if (c.description() != null) {
                x.put("description", c.description());
            }
            if (c.concept() != null) {
                x.put("concept", c.concept());
            }
            cols.add(x);
        }
        o.put("columns", cols);
        return o;
    }

    private static Map<String, Object> impactJson(Lineage.FieldImpact i) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("field", i.field());
        o.put("metrics", i.metrics());
        o.put("relationships", i.relationships());
        o.put("noImpact", i.noImpact());
        return o;
    }

    public Map<String, Object> crossModelLineage() throws SQLException {
        var models = publishedModels.all();
        var report = CrossModelLineage.analyze(models);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("models", report.models());

        List<Map<String, Object>> links = new ArrayList<>();
        for (var l : report.links()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("kind", l.kind().name());
            n.put("key", l.key());
            n.put("aModel", l.aModel());
            n.put("aRefs", l.aRefs());
            n.put("bModel", l.bModel());
            n.put("bRefs", l.bRefs());
            n.put("weak", l.weak());
            links.add(n);
        }
        out.put("links", links);

        var g = CrossModelLineage.graph(report);
        Map<String, Object> graph = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (var n : g.nodes()) {
            nodes.add(AdminSupport.map("id", n.id(), "name", n.name(),
                    "linkCount", n.linkCount()));
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        for (var e : g.edges()) {
            List<String> kinds = new ArrayList<>();
            e.kinds().forEach(k -> kinds.add(k.name()));
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("from", e.from());
            x.put("to", e.to());
            x.put("weight", e.weight());
            x.put("kinds", kinds);
            x.put("strong", e.strong());
            edges.add(x);
        }
        graph.put("nodes", nodes);
        graph.put("edges", edges);
        out.put("graph", graph);

        if (models.isEmpty()) {
            out.put("note", "还没有已发布的模型。发布后这里才有跨模型血缘可看。");
        } else if (models.size() == 1) {
            out.put("note", "只有一个已发布模型 —— 跨模型血缘要两个以上才有意义。");
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 模型表单（结构化读写）
    // ────────────────────────────────────────────────────────

    public Map<String, Object> modelStructureGet(long id) throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        Map<String, Object> out;
        try {
            var tree = ModelDocumentTree.parse(v.doc());
            var view = ModelDocumentTree.view(tree);
            out = modelViewBody(view);
            out.put("rev", v.rev());
            out.put("status", v.status().name());
            out.put("unsupported", collectUnsupportedModelKeys(tree));
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_doc",
                    "这份文档无法用表单编辑：" + e.getMessage()
                            + "。请切到 YAML 模式修正后再回来。");
        }
        return out;
    }

    public Map<String, Object> modelStructurePost(long id, ModelStructureRequest req)
            throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        if (v.status() != ModelVersion.Status.DRAFT) {
            throw new RequestValidationException(409, "not_draft",
                    "已发布的版本不可修改 —— 请新建一个草稿。");
        }
        int rev = req.rev() == null ? Integer.MIN_VALUE : req.rev();
        if (rev != v.rev()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("expectedRev", rev);
            details.put("actualRev", v.rev());
            throw new RequestValidationException(409, "conflict",
                    "版本已被他人修改（期望 rev=" + rev + "，实际 rev=" + v.rev()
                            + "）。请刷新后重试。", details);
        }

        var view = parseModelView(req);
        String newDoc;
        try {
            var tree = ModelDocumentTree.parse(v.doc());
            newDoc = ModelDocumentTree.write(ModelDocumentTree.replace(tree, view));
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_structure", e.getMessage());
        }

        String problem = null;
        try {
            ModelStore.validate(newDoc);
        } catch (IllegalArgumentException e) {
            problem = e.getMessage();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("doc", newDoc);
        out.put("rev", v.rev());
        if (problem == null) {
            out.put("note", "已生成新文档，尚未保存 —— 请检查后点保存");
        } else {
            out.put("problem", problem);
            out.put("note", "已生成新文档，但它现在还**不能保存** —— "
                    + "下面的问题修好之前，保存会被拒绝。");
        }
        return out;
    }

    private static Map<String, Object> modelViewBody(ModelDocumentTree.ModelView view) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", view.name());
        if (view.description() != null) {
            out.put("description", view.description());
        }
        List<Map<String, Object>> dsArr = new ArrayList<>();
        for (var d : view.datasets()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("name", d.name());
            n.put("source", d.source());
            if (d.description() != null) {
                n.put("description", d.description());
            }
            n.put("primaryKey", d.primaryKey());
            List<Map<String, Object>> fields = new ArrayList<>();
            for (var f : d.fields()) {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", f.name());
                fn.put("sql", f.sql());
                if (f.datatype() != null) {
                    fn.put("datatype", f.datatype());
                }
                fn.put("isTime", f.isTime());
                if (f.description() != null) {
                    fn.put("description", f.description());
                }
                if (f.concept() != null) {
                    fn.put("concept", f.concept());
                }
                fields.add(fn);
            }
            n.put("fields", fields);
            List<Map<String, Object>> dm = new ArrayList<>();
            for (var m : d.metrics()) {
                dm.add(metricNode(m));
            }
            n.put("metrics", dm);
            dsArr.add(n);
        }
        out.put("datasets", dsArr);
        List<Map<String, Object>> mArr = new ArrayList<>();
        for (var m : view.metrics()) {
            mArr.add(metricNode(m));
        }
        out.put("metrics", mArr);
        List<Map<String, Object>> rArr = new ArrayList<>();
        for (var r : view.relationships()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("name", r.name());
            n.put("from", r.from());
            n.put("to", r.to());
            n.put("fromColumns", r.fromColumns());
            n.put("toColumns", r.toColumns());
            if (r.cardinality() != null) {
                n.put("cardinality", r.cardinality());
            }
            if (r.hierarchy() != null) {
                n.put("hierarchy", r.hierarchy());
            }
            if (r.closureTable() != null) {
                n.put("closureTable", r.closureTable());
            }
            rArr.add(n);
        }
        out.put("relationships", rArr);
        return out;
    }

    private static Map<String, Object> metricNode(ModelDocumentTree.MetricView m) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("name", m.name());
        n.put("sql", m.sql());
        if (m.datatype() != null) {
            n.put("datatype", m.datatype());
        }
        if (m.description() != null) {
            n.put("description", m.description());
        }
        return n;
    }

    private static ModelDocumentTree.ModelView parseModelView(ModelStructureRequest req) {
        List<ModelDocumentTree.DatasetView> datasets = new ArrayList<>();
        if (req.datasets() != null) {
            for (var d : req.datasets()) {
                List<ModelDocumentTree.FieldView> fields = new ArrayList<>();
                if (d.fields() != null) {
                    for (var f : d.fields()) {
                        fields.add(new ModelDocumentTree.FieldView(
                                f.name(), f.sql(), f.datatype(),
                                f.isTime() != null && f.isTime(),
                                f.description(), f.concept()));
                    }
                }
                datasets.add(new ModelDocumentTree.DatasetView(
                        d.name(), d.source(),
                        d.primaryKey() == null ? List.of() : d.primaryKey(),
                        d.description(), fields, List.of()));
            }
        }
        List<ModelDocumentTree.RelationshipView> rels = new ArrayList<>();
        if (req.relationships() != null) {
            for (var r : req.relationships()) {
                rels.add(new ModelDocumentTree.RelationshipView(
                        r.name(), r.from(), r.to(),
                        r.fromColumns() == null ? List.of() : r.fromColumns(),
                        r.toColumns() == null ? List.of() : r.toColumns(),
                        r.cardinality(), r.hierarchy(), r.closureTable()));
            }
        }
        return new ModelDocumentTree.ModelView(
                req.name(), req.description(), datasets, List.of(), rels);
    }

    private static List<String> collectUnsupportedModelKeys(tools.jackson.databind.JsonNode tree) {
        java.util.Set<String> known = java.util.Set.of(
                "version", "name", "description", "datasets", "metrics", "relationships");
        LinkedHashSet<String> out = new LinkedHashSet<>();
        tree.propertyNames().forEach(f -> {
            if (!known.contains(f)) {
                out.add("(顶层) " + f);
            }
        });
        var dsArr = tree.get("datasets");
        if (dsArr != null && dsArr.isArray()) {
            java.util.Set<String> knownDs = java.util.Set.of(
                    "name", "source", "primary_key", "description", "fields", "metrics");
            for (var d : dsArr) {
                d.propertyNames().forEach(f -> {
                    if (!knownDs.contains(f)) {
                        out.add("datasets[].dataset." + f);
                    }
                });
            }
        }
        return new ArrayList<>(out);
    }

    // ────────────────────────────────────────────────────────
    // 概念归属编辑
    // ────────────────────────────────────────────────────────

    public Map<String, Object> editConcepts(long id, EditConceptsRequest req) throws SQLException {
        var v = store.byId(id).orElseThrow(() ->
                new RequestValidationException(404, "not_found", "版本不存在"));
        if (v.status() != ModelVersion.Status.DRAFT) {
            throw new RequestValidationException(409, "invalid_state",
                    "只有草稿能改概念归属。这个版本是 " + v.status());
        }
        if (req.changes() == null || req.changes().isEmpty()) {
            throw new RequestValidationException(400, "bad_request", "changes 不能为空");
        }

        List<ConceptEditor.Change> changes = new ArrayList<>();
        for (var n : req.changes()) {
            AdminSupport.requireText(n.dataset(), "dataset");
            AdminSupport.requireText(n.field(), "field");
            changes.add(new ConceptEditor.Change(n.dataset(), n.field(),
                    AdminSupport.optionalText(n.concept())));
        }

        String updated;
        try {
            updated = ConceptEditor.apply(v.doc(), changes);
        } catch (IllegalArgumentException e) {
            throw new RequestValidationException(400, "bad_request", e.getMessage());
        }

        try {
            ModelStore.validate(updated);
        } catch (IllegalArgumentException e) {
            log.error("概念编辑产出了不可解析的文档 version={}", id, e);
            throw new RequestValidationException(500, "internal",
                    "编辑后的文档无法解析，已放弃本次改动。这是个 bug，请报告。");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("doc", updated);
        out.put("rev", v.rev());
        out.put("note", "已生成新文档，尚未保存 —— 请检查后点保存");
        return out;
    }
}
