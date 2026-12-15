package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ConceptReferences;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.web.config.AccessPolicyStore;
import com.liusongbo.cairn.web.config.ClosureTableCheck;
import com.liusongbo.cairn.web.config.CommentStore;
import com.liusongbo.cairn.web.config.DataSourceStore;
import com.liusongbo.cairn.web.config.HealthWatch;
import com.liusongbo.cairn.web.config.MetricOwnerStore;
import com.liusongbo.cairn.web.config.ModelStore;
import com.liusongbo.cairn.web.config.ModelVersion;
import com.liusongbo.cairn.web.config.OntologyStore;
import com.liusongbo.cairn.web.config.TableExistenceCheck;
import com.liusongbo.cairn.web.dto.ConceptListResponse;
import com.liusongbo.cairn.web.dto.ConceptView;
import com.liusongbo.cairn.web.dto.DanglingRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 配置台共享状态与依赖。
 *
 * <p>原来这些字段与业务逻辑全塞在 {@code ModelAdminServer}（4000 行）里。
 * 现在状态只留在这里，业务分别落到 {@link AdminService} 与各领域服务，
 * 控制器只负责 HTTP 绑定与封套。
 */
public class AdminContext {

    private static final Logger log = LoggerFactory.getLogger(AdminContext.class);

    private final ModelStore store;
    private final Connection auditConn;
    private final String defaultDialect;

    private final OntologyStore ontologies;
    private final AccessPolicyStore accessPolicies;
    private final DataSourceStore dataSources;
    private final MetricOwnerStore metricOwners;
    private final CommentStore comments;
    private final HealthWatch healthWatch;

    private volatile Callable<Connection> tableCheckConn = TableExistenceCheck::openFromEnv;
    private volatile Function<String, Connection> businessConn;
    private volatile Function<String, String> businessDialect;

    private volatile Ontology activeOntology = Ontology.empty();
    private volatile boolean conceptCheckEnabled = false;
    private volatile Consumer<Ontology> ontologyListener = o -> { };

    private volatile String queryBase;
    private volatile Consumer<AccessPolicy> policyListener = p -> { };
    private volatile AccessPolicy activePolicy = RuleBasedPolicy.empty();
    private volatile boolean policyEnforced = true;

    public AdminContext(ModelStore store, Connection auditConn, String defaultDialect) {
        this.store = store;
        this.auditConn = auditConn;
        this.defaultDialect = defaultDialect == null ? "postgresql" : defaultDialect;
        this.ontologies = new OntologyStore(store.connection());
        this.accessPolicies = new AccessPolicyStore(store.connection());
        this.dataSources = new DataSourceStore(store.connection());
        this.metricOwners = new MetricOwnerStore(store.connection());
        this.comments = new CommentStore(store.connection());
        this.healthWatch = new HealthWatch(store.connection());
    }

    // ── 依赖与只读访问 ──

    public ModelStore store() {
        return store;
    }

    public Connection auditConn() {
        return auditConn;
    }

    public String defaultDialect() {
        return defaultDialect;
    }

    public OntologyStore ontologies() {
        return ontologies;
    }

    public AccessPolicyStore accessPolicies() {
        return accessPolicies;
    }

    public DataSourceStore dataSources() {
        return dataSources;
    }

    public MetricOwnerStore metricOwners() {
        return metricOwners;
    }

    public CommentStore comments() {
        return comments;
    }

    public HealthWatch healthWatch() {
        return healthWatch;
    }

    // ── 运行时注入 ──

    public void setTableCheckConnection(Callable<Connection> supplier) {
        this.tableCheckConn = supplier == null
                ? TableExistenceCheck::openFromEnv : supplier;
    }

    public void setBusinessConnections(Function<String, Connection> open,
                                       Function<String, String> dialect) {
        this.businessConn = open;
        this.businessDialect = dialect;
    }

    public void setActiveOntology(Ontology o) {
        setActiveOntology(o, false);
    }

    public void setActiveOntology(Ontology o, boolean published) {
        this.activeOntology = o == null ? Ontology.empty() : o;
        this.conceptCheckEnabled = published;
    }

    public boolean conceptCheckEnabled() {
        return conceptCheckEnabled;
    }

    public Ontology activeOntology() {
        return activeOntology;
    }

    public void onOntologyChanged(Consumer<Ontology> listener) {
        this.ontologyListener = listener == null ? o -> { } : listener;
    }

    public void notifyOntologyChanged(Ontology o) {
        ontologyListener.accept(o);
    }

    public void setQueryBase(String base) {
        this.queryBase = base == null || base.isBlank()
                ? null
                : (base.endsWith("/") ? base.substring(0, base.length() - 1) : base);
    }

    public String queryBase() {
        return queryBase;
    }

    public void onPolicyChanged(Consumer<AccessPolicy> listener) {
        this.policyListener = listener == null ? p -> { } : listener;
    }

    public void notifyPolicyChanged(AccessPolicy p) {
        policyListener.accept(p);
    }

    public AccessPolicy loadPolicy() {
        AccessPolicy p;
        try {
            p = accessPolicies.load();
        } catch (Exception e) {
            log.error("权限策略加载失败，回退到全拒：{}", e.getMessage());
            p = RuleBasedPolicy.empty();
        }
        activePolicy = p;
        return p;
    }

    public AccessPolicy activePolicy() {
        return activePolicy;
    }

    public void setActivePolicy(AccessPolicy p) {
        this.activePolicy = p == null ? RuleBasedPolicy.empty() : p;
    }

    public void setPolicyEnforced(boolean enforced) {
        this.policyEnforced = enforced;
    }

    public boolean policyEnforced() {
        return policyEnforced;
    }

    // ── 共享业务辅助 ──

    /** 所有已发布模型，模型名 → 解析后的模型。解析失败跳过并告警。 */
    public Map<String, SemanticModel> publishedModels() throws SQLException {
        Map<String, SemanticModel> out = new LinkedHashMap<>();
        for (var summary : store.listModels()) {
            var published = store.published(summary.id()).orElse(null);
            if (published == null) {
                continue;
            }
            try {
                out.put(summary.name(), ModelStore.validate(published.doc()));
            } catch (IllegalArgumentException e) {
                log.warn("模型「{}」的已发布版本无法解析，跳过：{}",
                        summary.name(), e.getMessage());
            }
        }
        return out;
    }

    public List<ModelLint.Finding> lintOf(SemanticModel model) {
        return conceptCheckEnabled
                ? ModelLint.check(model, activeOntology, activeOntology.concepts())
                : ModelLint.check(model);
    }

    /** 概念列表 —— 编辑器做下拉与层级展示用。 */
    public ConceptListResponse conceptList() throws SQLException {
        var published = publishedModels();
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
            if (conceptCheckEnabled) {
                for (var r : ConceptReferences.dangling(
                        entry.getValue(), activeOntology.concepts())) {
                    dangling.add(new DanglingRef(entry.getKey(),
                            r.dataset(), r.field(), r.concept()));
                }
            }
        }

        List<ConceptView> views = new ArrayList<>();
        for (var c : activeOntology.conceptInfos()) {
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
                activeOntology.name(),
                activeOntology.concepts().isEmpty(),
                views,
                dangling.size(),
                dangling);
    }

    /** 校验 source 指向的表存在。按数据源分批。 */
    public TableExistenceCheck.Result checkTables(SemanticModel model) {
        if (businessConn != null) {
            return checkPerDatasource(model,
                    (datasets, c) -> TableExistenceCheck.checkDatasets(
                            datasets, c.conn(), c.dialect()),
                    TableExistenceCheck.Result::skip);
        }
        Connection conn = null;
        try {
            conn = tableCheckConn.call();
            return TableExistenceCheck.check(model, conn, SqlDialect.of(defaultDialect));
        } catch (Exception e) {
            log.warn("发布前表校验跳过：{}", e.getMessage());
            return TableExistenceCheck.Result.skip(
                    "连接业务库失败，未校验表是否存在：" + e.getMessage());
        } finally {
            closeQuietly(conn);
        }
    }

    /** 校验闭包表展开完整。按数据源分别验。 */
    public ClosureTableCheck.Result checkClosureTables(SemanticModel model) {
        if (businessConn != null) {
            return checkPerDatasource(model,
                    (datasets, c) -> ClosureTableCheck.checkDatasets(model, datasets, c.conn()),
                    ClosureTableCheck.Result::skip);
        }
        Connection conn = null;
        try {
            conn = tableCheckConn.call();
            return ClosureTableCheck.check(model, conn);
        } catch (Exception e) {
            log.warn("发布前闭包表校验跳过：{}", e.getMessage());
            return ClosureTableCheck.Result.skip(
                    "连接业务库失败，未校验闭包表：" + e.getMessage());
        } finally {
            closeQuietly(conn);
        }
    }

    private <R> R checkPerDatasource(
            SemanticModel model,
            BiFunction<java.util.Collection<Dataset>, DatasourceConn, R> checkOne,
            Function<String, R> skip) {
        List<String> skippedSources = new ArrayList<>();
        List<R> results = new ArrayList<>();
        for (var e : groupByDatasource(model).entrySet()) {
            Connection conn = null;
            try {
                conn = businessConn.apply(e.getKey());
            } catch (RuntimeException ex) {
                log.warn("发布校验跳过数据源「{}」：{}", e.getKey(), ex.getMessage());
                skippedSources.add(e.getKey() + "（" + ex.getMessage() + "）");
                continue;
            }
            try {
                results.add(checkOne.apply(e.getValue(),
                        new DatasourceConn(conn, dialectOfDatasource(e.getKey()))));
            } catch (RuntimeException ex) {
                log.warn("发布校验数据源「{}」出错：{}", e.getKey(), ex.getMessage());
                return skip.apply("校验数据源「" + e.getKey() + "」时出错：" + ex.getMessage());
            } finally {
                closeQuietly(conn);
            }
        }
        return merge(results, skippedSources, skip);
    }

    @SuppressWarnings("unchecked")
    private <R> R merge(List<R> results, List<String> skippedSources,
                        Function<String, R> skip) {
        for (R r : results) {
            if (r instanceof TableExistenceCheck.Result t) {
                if (!t.ok()) {
                    return r;
                }
                if (t.skipped()) {
                    skippedSources.add(t.reason());
                }
            } else if (r instanceof ClosureTableCheck.Result c) {
                if (!c.ok()) {
                    return r;
                }
                if (c.skipped()) {
                    skippedSources.add(c.reason());
                }
            }
        }
        if (results.isEmpty()) {
            return skip.apply("没有可校验的数据源连接");
        }
        if (!skippedSources.isEmpty()) {
            return skip.apply("这些数据源没法校验：" + String.join("、", skippedSources));
        }
        return results.get(0);
    }

    private SqlDialect dialectOfDatasource(String name) {
        if (businessDialect == null) {
            return SqlDialect.of(defaultDialect);
        }
        String d = businessDialect.apply(name);
        return d == null ? SqlDialect.of(defaultDialect) : SqlDialect.of(d);
    }

    private record DatasourceConn(Connection conn, SqlDialect dialect) {
    }

    private static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // 关闭失败不影响结论
            }
        }
    }

    private static Map<String, List<Dataset>> groupByDatasource(SemanticModel model) {
        Map<String, List<Dataset>> out = new LinkedHashMap<>();
        for (var ds : model.datasets().values()) {
            out.computeIfAbsent(
                    com.liusongbo.cairn.exec.DataSourceConfig.datasourceOf(ds.source()),
                    k -> new ArrayList<>()).add(ds);
        }
        return out;
    }

    /** 影响面 JSON 形态：预览与发布共用。 */
    public static Map<String, Object> impactBody(
            Map<String, List<ConceptReferences.Reference>> impact) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> affected = new ArrayList<>();
        int total = 0;
        for (var e : impact.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", e.getKey());
            List<Map<String, Object>> fields = new ArrayList<>();
            for (var r : e.getValue()) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("dataset", r.dataset());
                f.put("field", r.field());
                f.put("concept", r.concept());
                fields.add(f);
            }
            m.put("fields", fields);
            affected.add(m);
            total += e.getValue().size();
        }
        out.put("affectedModels", affected);
        out.put("affectedFieldCount", total);
        if (total > 0) {
            out.put("warning", "这次发布让 " + impact.size() + " 个已发布模型的 "
                    + total + " 个字段变成悬空引用。按这些概念筛选将不再展开子类型，"
                    + "但查询不会报错 —— 请尽快修模型，或恢复被删除的概念。");
        }
        return out;
    }

    // ── map 构造与文本辅助 ──

    public static Map<String, Object> map() {
        return new LinkedHashMap<>();
    }

    public static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    public static void putIfNotNull(Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    public static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少字段：" + field);
        }
        return value;
    }

    public static String textOr(String value, String fallback) {
        return value == null ? fallback : value;
    }

    public static String optionalText(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public static String yamlScalar(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\"";
    }

    /** 当前所有已发布模型里引用的 source 前缀。 */
    public TreeSet<String> referencedPrefixes() throws SQLException {
        var used = new TreeSet<String>();
        for (var summary : store.listModels()) {
            var published = store.published(summary.id()).orElse(null);
            if (published == null) {
                continue;
            }
            try {
                var model = ModelStore.validate(published.doc());
                for (var d : model.datasets().values()) {
                    used.add(com.liusongbo.cairn.exec.DataSourceConfig
                            .datasourceOf(d.source()));
                }
            } catch (IllegalArgumentException ignored) {
                // 解析失败的已发布模型不计入
            }
        }
        return used;
    }

    /** 默认方言的 SqlDialect。 */
    public SqlDialect sqlDialect() {
        return SqlDialect.of(defaultDialect);
    }

    /** 一个模型版本的完整视图。 */
    public static Map<String, Object> versionMap(ModelVersion v) {
        Map<String, Object> o = map();
        o.put("id", v.id());
        o.put("modelId", v.modelId());
        o.put("versionNo", v.versionNo());
        o.put("status", v.status().name());
        o.put("rev", v.rev());
        o.put("createdBy", v.createdBy());
        o.put("updatedBy", v.updatedBy());
        o.put("doc", v.doc());
        return o;
    }
}
