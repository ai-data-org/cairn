package com.cairn.runtime.config;

import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.plan.Planner;
import com.cairn.spec.plan.RejectionReason;
import com.cairn.spec.ossie.ModelLint;
import com.cairn.runtime.web.dto.ConceptListResponse;
import com.cairn.runtime.web.dto.ConceptView;
import com.cairn.runtime.web.dto.DanglingRef;
import com.cairn.runtime.web.dto.MetaResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * 配置管理的 HTTP 端点。Web 平台的后端。
 *
 * <h2>端点</h2>
 *
 * <pre>
 *   GET  /admin/models                       列出模型
 *   POST /admin/models                       新建模型
 *   GET  /admin/models/{name}/versions       列出版本
 *   POST /admin/models/{name}/versions       新建草稿
 *   GET  /admin/versions/{id}                取版本内容
 *   PUT  /admin/versions/{id}                更新草稿（乐观锁）
 *   POST /admin/versions/{id}/publish        发布
 *   POST /admin/versions/{id}/lint           体检（不发布）
 *   POST /admin/versions/{id}/preview        预览：编译成 SQL，**不执行**
 *   GET  /admin/versions/{id}/lineage        血缘（L3.1）：指标读什么、字段被谁读
 *   GET  /admin/lineage                      跨模型血缘：已发布模型之间靠什么连起来
 * </pre>
 *
 * <h2>为什么预览不执行</h2>
 *
 * <p>见 ADR-0010：草稿不能出数据。预览只告诉你「这个配置会编译成什么 SQL」，
 * 让你验证对不对，但不返回数据 —— 一旦草稿能出数据，就有人拿它做决策，
 * 而出错时「那是草稿」不能作为理由。
 *
 * <h2>与 /query 分开是刻意的</h2>
 *
 * <p>配置管理端点的权限模型与查询不同（前者是「谁能改模型」，
 * 后者是「谁能查数据」）。混在一起会让两种权限纠缠。
 *
 * <p>现在这个端点**不做权限检查** —— 它要部署在内网，由反向代理做认证。
 * 生产部署时必须配。这一点写在启动日志里。
 */
public final class ModelAdminServer {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ModelAdminServer.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ModelStore store;
    /** Spring 上下文。由 {@code start()} 建，{@code stop()} 关。 */
    private org.springframework.context.ConfigurableApplicationContext context;
    /** 审计库连接，用于影响面回放。**为 null 时影响面不可用**（见 ADR-0011）。 */
    private final java.sql.Connection auditConn;
    private final String defaultDialect;
    /** 本体存储 —— 与模型同库（ADR-0014）。 */
    private final OntologyStore ontologies;
    /**
     * 发布时表校验用的业务库连接。默认从 {@code CAIRN_JDBC_URL} 开临时连接；
     * 测试可以注入一个 H2 连接，不必改环境变量。
     *
     * <p>**每次调用都要返回一条可用的连接**，由调用方负责关。
     * 返回 null 表示「没有业务库」→ 跳过校验。
     */
    private java.util.concurrent.Callable<java.sql.Connection> tableCheckConn =
            TableExistenceCheck::openFromEnv;

    /**
     * 按数据源名开业务库连接。**配置库模式下必须接上** —— 那里的业务库
     * 来自数据源注册表，不是 {@code CAIRN_JDBC_URL}。
     *
     * <p>早先只认环境变量，于是配置库模式下的发布校验永远是「跳过」：
     * 界面显示「已发布」，而表是否存在、闭包表是否完整一项都没验过。
     * 那正是这个项目在防的「看起来验过了」。
     *
     * <p>为 null 时回落到 {@link #tableCheckConn}（单库部署的老行为）。
     */
    private volatile java.util.function.Function<String, java.sql.Connection> businessConn;
    /** 每个数据源的方言。{@link #businessConn} 为 null 时不用。 */
    private volatile java.util.function.Function<String, String> businessDialect;
    /** 当前生效的本体。本体发布后刷新。 */
    private volatile com.cairn.ontology.Ontology activeOntology =
            com.cairn.ontology.Ontology.empty();

    /**
     * 概念检查是否启用 —— **不能靠 {@code activeOntology.concepts().isEmpty()} 判断**。
     *
     * <h2>为什么需要这个布尔值</h2>
     *
     * <p>「从未发布过本体」与「发布了一个概念集为空的本体」在 {@link #activeOntology}
     * 上长得一模一样（都是 {@code Ontology.empty()} 或等价物），但两者应当区别对待：
     *
     * <ul>
     *   <li><b>从未发布</b> —— 模型可以完全不用本体，声明了 concept 也不该报错</li>
     *   <li><b>已发布但为空</b> —— 本体这个能力被启用了，此时声明了 concept
     *       就是悬空，要报</li>
     * </ul>
     *
     * <p>早先用「概念集是否为空」兼表两者，导致发布放行、体检报错 ——
     * 同一状态两处结论相反。现在用这个字段显式区分。
     */
    private volatile boolean conceptCheckEnabled = false;

    /**
     * 本体更新后的回调。**查询服务也要换本体** —— 只刷配置台自己的那份，
     * 用户在界面上看到「已发布」，去查询却发现没生效。
     */
    private volatile java.util.function.Consumer<com.cairn.ontology.Ontology>
            ontologyListener = o -> { };

    /** 权限策略存储。与模型同库 —— 它是配置，不是数据。 */
    private final AccessPolicyStore accessPolicies;

    /** 数据源注册。密码不在这里 —— 见 DataSourceStore 的类注释。 */
    private final DataSourceStore dataSources;

    /** 指标责任人。与模型版本解耦 —— 见 MetricOwnerStore 的类注释。 */
    private final MetricOwnerStore metricOwners;

    /** 协作评论。追加式，不可编辑不可删除。 */
    private final CommentStore comments;

    /** 定时体检快照。用于「和上次比变了什么」。 */
    private final HealthWatch healthWatch;

    /**
     * 查询服务的地址。试查把它**转发**过去，而不是自己编译一遍。
     *
     * <p>转发是刻意的：试查必须走真实链路（权限 → 规划 → 执行 → 审计）。
     * 自己编译一遍会得到「试查通过、实际查询失败」这种最坏的反馈 ——
     * 用户以为配好了，业务方一查就报错。
     *
     * <p>null 表示没有查询服务（配置台单独起时）。那时试查返回「不可用」。
     */
    private volatile String queryBase;

    /**
     * 策略更新后的回调。**查询服务也要换** —— 只刷配置台自己的那份，
     * 运维在界面上看到「已保存」，去查询发现还是旧规则。
     */
    private volatile java.util.function.Consumer<com.cairn.spec.auth.AccessPolicy>
            policyListener = p -> { };

    /**
     * 当前生效的策略。**与查询侧那份是同一个对象** ——
     * 试算必须用真正在跑的策略，不能用库里那份。
     *
     * <p>两者会不一致的情形：保存成功但监听器抛异常、或者有人直接
     * 改了库。那时候「试算说 ALLOW，真查却是 FORBIDDEN」比不给试算更糟。
     */
    private volatile com.cairn.spec.auth.AccessPolicy activePolicy =
            com.cairn.spec.auth.RuleBasedPolicy.empty();

    /**
     * 查询侧是不是真的在按这份策略拦人。
     *
     * <p>{@code --open} 模式下查询侧是全放行，库里那份策略不生效。
     * 这时候如果界面还说「未配置策略，所有查询都会被拒绝」，
     * 就是在撒谎 —— 用户按这句话去配策略，配完发现行为没变。
     */
    private volatile boolean policyEnforced = true;

    private ModelAdminServer(ModelStore store,
                             java.sql.Connection auditConn, String defaultDialect) {
        this.store = store;
        this.auditConn = auditConn;
        this.defaultDialect = defaultDialect;
        this.ontologies = new OntologyStore(store.connection());
        this.accessPolicies = new AccessPolicyStore(store.connection());
        this.dataSources = new DataSourceStore(store.connection());
        this.metricOwners = new MetricOwnerStore(store.connection());
        this.comments = new CommentStore(store.connection());
        this.healthWatch = new HealthWatch(store.connection());
    }

    /**
     * 注入业务库连接提供者（测试用）。
     *
     * <p>生产不调它 —— 默认实现读 {@code CAIRN_JDBC_URL}。
     * 暴露这个是因为「改环境变量」在测试里不可行（JVM 不鼓励改 env），
     * 而表校验必须能测到「真拦」这条路径，不能只测「跳过」。
     */
    void setTableCheckConnection(java.util.concurrent.Callable<java.sql.Connection> supplier) {
        this.tableCheckConn = supplier == null
                ? TableExistenceCheck::openFromEnv : supplier;
    }

    /**
     * 按数据源开连接（配置库模式）。{@code open} 收到的是数据源名
     * （{@code dw.orders} → {@code dw}），拿不到时应当抛异常而不是返回 null ——
     * 抛异常会被转成「跳过并说明原因」，返回 null 会被当成「没有业务库」。
     *
     * @param open     数据源名 → 连接
     * @param dialect  数据源名 → 方言名（{@code mysql} / {@code postgresql} / …）
     */
    public void setBusinessConnections(java.util.function.Function<String, java.sql.Connection> open,
                                       java.util.function.Function<String, String> dialect) {
        this.businessConn = open;
        this.businessDialect = dialect;
    }

    /** 注入当前生效的本体。启动时与本体发布后调用。 */
    public void setActiveOntology(com.cairn.ontology.Ontology o) {
        setActiveOntology(o, false);
    }

    /**
     * 注入当前生效的本体，并指明**它是不是从「已发布」来的**。
     *
     * @param o              本体。null 视为空
     * @param published      {@code true} 表示库里存在一个已发布的本体版本 ——
     *                       即使它的概念集为空，也说明本体能力已启用，
     *                       此时声明了 concept 的字段就该校验
     */
    public void setActiveOntology(com.cairn.ontology.Ontology o, boolean published) {
        this.activeOntology = o == null ? com.cairn.ontology.Ontology.empty() : o;
        this.conceptCheckEnabled = published;
    }

    /** 概念检查是否启用。测试与启动日志用它，避免反复推断。 */
    public boolean conceptCheckEnabled() {
        return conceptCheckEnabled;
    }

    /** 注册本体变更的监听者。查询服务用它把新本体接过去。 */
    public void onOntologyChanged(
            java.util.function.Consumer<com.cairn.ontology.Ontology> listener) {
        this.ontologyListener = listener == null ? o -> { } : listener;
    }

    /** 告诉配置台查询服务在哪 —— 试查要转发过去。 */
    public void setQueryBase(String base) {
        this.queryBase = base == null || base.isBlank()
                ? null
                : (base.endsWith("/") ? base.substring(0, base.length() - 1) : base);
    }

    /** 注册策略变更的监听者。查询服务用它把新策略接过去。 */
    public void onPolicyChanged(
            java.util.function.Consumer<com.cairn.spec.auth.AccessPolicy> listener) {
        this.policyListener = listener == null ? p -> { } : listener;
    }

    /** 启动时读一次策略。库里没有 → 全拒。 */
    public com.cairn.spec.auth.AccessPolicy loadPolicy() {
        com.cairn.spec.auth.AccessPolicy p;
        try {
            p = accessPolicies.load();
        } catch (Exception e) {
            // 库里那份坏了。**回退到全拒**，不是回退到上次成功的那份 ——
            // 见 AccessPolicyStore 的类注释
            log.error("权限策略加载失败，回退到全拒：{}", e.getMessage());
            p = com.cairn.spec.auth.RuleBasedPolicy.empty();
        }
        activePolicy = p;
        return p;
    }

    /** 当前生效的策略（试算用）。 */
    public com.cairn.spec.auth.AccessPolicy activePolicy() {
        return activePolicy;
    }

    /**
     * 告诉界面查询侧到底有没有在拦人。
     *
     * @param enforced {@code false} 表示服务以 {@code --open} 跑着，
     *                 策略存了但不生效
     */
    public void setPolicyEnforced(boolean enforced) {
        this.policyEnforced = enforced;
    }

    public static ModelAdminServer start(int port, ModelStore store) throws IOException, SQLException {
        return start(port, store, null, "postgresql");
    }

    /**
     * @param auditConn      审计库连接。**为 null 时影响面显示「不可用」**，
     *                       而不是「无影响」—— 后者是假的安全感
     * @param defaultDialect 影响面回放用的方言
     */
    public static ModelAdminServer start(int port, ModelStore store,
                                         java.sql.Connection auditConn,
                                         String defaultDialect)
            throws IOException, SQLException {
        ModelAdminServer s = new ModelAdminServer(store, auditConn, defaultDialect);
        s.context = new org.springframework.boot.builder.SpringApplicationBuilder(
                com.cairn.runtime.spring.AdminSpringConfig.class)
                .web(org.springframework.boot.WebApplicationType.SERVLET)
                .properties(
                        "server.port=" + port,
                        "spring.main.banner-mode=off")
                .initializers((org.springframework.context.ConfigurableApplicationContext c) ->
                        c.getBeanFactory().registerSingleton("cairnAdminServer", s))
                .run();
        log.info("配置管理端点监听 :{}", s.port());
        log.warn("配置管理端点不做认证。必须部署在内网或反向代理认证之后。");
        return s;
    }

    public int port() {
        return ((org.springframework.boot.web.server.context.WebServerApplicationContext) context)
                .getWebServer().getPort();
    }

    /** 配置台的路由入口，由 Spring 控制器调用。 */
    public void handle(AdminRequest req, AdminResponse res) throws IOException {
        handleInternal(req, res);
    }

    /** 静态资源入口，由 Spring 控制器调用。 */
    public void handleStatic(AdminRequest req, AdminResponse res) throws IOException {
        handleStaticInternal(req, res);
    }

    /**
     * 托管前端产物。
     *
     * <p>从 classpath 的 {@code /console/} 找 —— 构建时把 dist 拷进去。
     * 找不到时返回一句明确的提示，而不是 404 —— 那会让人以为服务挂了。
     *
     * <p>SPA 路由：不匹配文件的路径返回 index.html，让前端路由处理。
     */
    private void handleStaticInternal(AdminRequest req, AdminResponse res) throws IOException {
        String raw = req.path();
        String path = raw.substring("/console/".length());
        if (path.isEmpty()) {
            path = "index.html";
        }

        byte[] body = readResource("/console/" + path);
        String contentType = contentTypeOf(path);
        if (body == null) {
            if (path.contains(".")) {
                // 有扩展名但找不到 → 真的没有这个文件
                respond(res, 404, error("not_found", "静态资源不存在：" + path,
                        java.util.Map.of()));
                return;
            }
            // 没有扩展名 → SPA 路由，交给 index.html
            body = readResource("/console/index.html");
            contentType = "text/html; charset=utf-8";
            if (body == null) {
                String msg = "前端未构建。在 cairn-console 目录执行 npm run build，"
                        + "然后把 dist 内容放到 classpath 的 /console/ 下。";
                respond(res, 503, error("no_console", msg, java.util.Map.of()));
                return;
            }
        }

        res.header("Content-Type", contentType);
        res.status(200);
        try (OutputStream out = res.body()) {
            out.write(body);
        }
    }

    private static byte[] readResource(String name) {
        try (var in = ModelAdminServer.class.getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    private static String contentTypeOf(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }

    public void stop() {
        if (context != null) { context.close(); }
    }

    // ────────────────────────────────────────────────────────

    private void handleInternal(AdminRequest req, AdminResponse res) throws IOException {
        try {
            route(req, res);
        } catch (ModelStore.ConflictException e) {
            respond(res, 409, error("conflict", e.getMessage(), java.util.Map.of(
                    "expectedRev", e.expected(), "actualRev", e.actual())));
        } catch (IllegalArgumentException e) {
            respond(res, 400, error("bad_request", e.getMessage(), java.util.Map.<String, Object>of()));
        } catch (IllegalStateException e) {
            respond(res, 409, error("invalid_state", e.getMessage(), java.util.Map.<String, Object>of()));
        } catch (SQLException e) {
            log.error("配置库操作失败：{}", e.getMessage(), e);
            respond(res, 500, error("db_error", "数据库错误", java.util.Map.<String, Object>of()));
        }
    }

    private void route(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        String path = req.path();
        String method = req.method();

        /*
         * 服务端自身信息。
         *
         * 前端的「预览/编译」需要一个默认方言。之前它写死 postgresql ——
         * 数据源其实是 MySQL 时，预览出来的 SQL 用双引号，看起来像是
         * 引擎生成的（实际就是），贴到 MySQL 里却语法错。
         * 让前端问服务端要，只有一处真相。
         */
        // 老路径双通道：实现已搬到新控制器 MetaController（/api/v1/meta、
        // /api/v1/concepts）。这里仍输出旧的无封套形状，阶段 5 删除。
        if (path.equals("/admin/meta")) {
            if (!"GET".equals(method)) {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
                return;
            }
            respond(res, 200, metaController().metaData());
            return;
        }

        // 概念列表：编辑器辅助用（ADR-0014）
        if (path.equals("/admin/concepts")) {
            if ("GET".equals(method)) {
                respond(res, 200, metaController().conceptsData());
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // 本体 CRUD
        if (path.equals("/admin/ontologies")) {
            if ("GET".equals(method)) {
                listOntologies(req, res);
            } else if ("POST".equals(method)) {
                createOntology(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET / POST", java.util.Map.of()));
            }
            return;
        }

        // /admin/ontologies/{name} —— DELETE 废弃一个本体（软删除）
        if (path.matches("/admin/ontologies/[^/]+") && "DELETE".equals(method)) {
            deleteOntology(req, res, path.split("/")[3]);
            return;
        }

        if (path.matches("/admin/ontologies/[^/]+/versions")) {
            String name = path.split("/")[3];
            if ("GET".equals(method)) {
                listOntologyVersions(req, res, name);
            } else if ("POST".equals(method)) {
                createOntologyDraft(req, res, name);
            } else {
                respond(res, 405, error("method", "只支持 GET / POST", java.util.Map.of()));
            }
            return;
        }

        if (path.startsWith("/admin/ontology-versions/")) {
            String[] parts = path.substring("/admin/ontology-versions/".length()).split("/");
            long id;
            try {
                id = Long.parseLong(parts[0]);
            } catch (NumberFormatException e) {
                respond(res, 400, error("bad_request", "版本 id 不是数字", java.util.Map.of()));
                return;
            }
            String action = parts.length > 1 ? parts[1] : "";
            switch (action) {
                case "" -> {
                    if ("GET".equals(method)) {
                        getOntologyVersion(req, res, id);
                    } else if ("PUT".equals(method)) {
                        updateOntologyDraft(req, res, id);
                    } else {
                        respond(res, 405, error("method", "只支持 GET / PUT", java.util.Map.of()));
                    }
                }
                case "publish" -> publishOntology(req, res, id);
                case "impact" -> ontologyImpact(req, res, id);
                // 结构化读写（表单模式，ADR-0021）
                case "structure" -> ontologyStructure(req, res, id);
                default -> respond(res, 404,
                        error("not_found", "未知操作：" + action, java.util.Map.of()));
            }
            return;
        }

        if (path.equals("/admin/models")) {
            if ("GET".equals(method)) {
                listModels(req, res);
            } else if ("POST".equals(method)) {
                createModel(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET / POST", java.util.Map.<String, Object>of()));
            }
            return;
        }

        // /admin/lineage —— 跨模型血缘。不带版本 id：它比的是**已发布**模型之间
        if (path.equals("/admin/lineage")) {
            if ("GET".equals(method)) {
                crossModelLineage(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // /admin/try —— 带身份与审计的试查。转发到查询服务，
        // 走真实链路（权限 → 规划 → 执行 → 审计）
        if (path.equals("/admin/try")) {
            if ("POST".equals(method)) {
                tryQuery(req, res);
            } else {
                respond(res, 405, error("method", "只支持 POST", java.util.Map.of()));
            }
            return;
        }

        // /admin/search —— 跨模型搜指标 / 表 / 字段。「这个指标在哪」
        if (path.equals("/admin/search")) {
            if ("GET".equals(method)) {
                searchCatalog(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // /admin/datasources —— 数据源注册。密码不在这里（环境变量），
        // 所以响应里只有 URL / 用户名 / 环境变量名
        if (path.equals("/admin/datasources")) {
            switch (method) {
                case "GET" -> listDataSources(req, res);
                case "POST" -> createDataSource(req, res);
                default -> respond(res, 405, error("method", "只支持 GET / POST",
                        java.util.Map.of()));
            }
            return;
        }
        if (path.matches("/admin/datasources/[^/]+/test") && "POST".equals(method)) {
            testDataSource(req, res, path.split("/")[3]);
            return;
        }
        if (path.matches("/admin/datasources/[^/]+")) {
            String name = path.split("/")[3];
            switch (method) {
                case "PUT" -> updateDataSource(req, res, name);
                case "DELETE" -> deleteDataSource(req, res, name);
                default -> respond(res, 405, error("method", "只支持 PUT / DELETE",
                        java.util.Map.of()));
            }
            return;
        }

        // /admin/audit —— 审计查询。合规的第一问：「谁在什么时候查了什么」
        if (path.equals("/admin/audit")) {
            if ("GET".equals(method)) {
                queryAudit(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // /admin/health —— 全部已发布模型的健康度。
        // 只算已发布的：草稿的健康度没有意义（它对查询端不存在），
        // 而且「草稿很糟」会让人以为生产出了问题。
        if (path.equals("/admin/health")) {
            if ("GET".equals(method)) {
                healthAll(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // /admin/health/run —— 跑一轮体检并写快照，返回需要播报的变化。
        // 定时任务与界面上的「立即体检」都打这个。
        if (path.equals("/admin/health/run")) {
            if ("POST".equals(method)) {
                healthRun(req, res);
            } else {
                respond(res, 405, error("method", "只支持 POST", java.util.Map.of()));
            }
            return;
        }

        // /admin/health/history?model=&days= —— 某个模型的分数趋势
        if (path.equals("/admin/health/history")) {
            if ("GET".equals(method)) {
                healthHistory(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // /admin/owners —— 指标责任人与 SLA。支持 GET（列表 / 对账）与 PUT（保存）
        if (path.equals("/admin/owners")) {
            switch (method) {
                case "GET" -> listOwners(req, res);
                case "PUT" -> saveOwner(req, res);
                default -> respond(res, 405, error("method", "只支持 GET / PUT",
                        java.util.Map.of()));
            }
            return;
        }

        // /admin/owners/{model}/{metric} —— 删除一条责任人记录
        if (path.matches("/admin/owners/[^/]+/[^/]+") && "DELETE".equals(method)) {
            String[] parts = path.split("/");
            deleteOwner(req, res, parts[3], parts[4]);
            return;
        }

        // /admin/comments?subject=... —— 列出 / 追加评论。
        // **没有 PUT 与 DELETE** —— 追加式，见 CommentStore 的类注释
        if (path.equals("/admin/comments")) {
            switch (method) {
                case "GET" -> listComments(req, res);
                case "POST" -> addComment(req, res);
                default -> respond(res, 405, error("method",
                        "只支持 GET / POST。评论不可编辑、不可删除 —— 追加式记录",
                        java.util.Map.of()));
            }
            return;
        }

        // /admin/comments/for-model?model=... —— 模型及其指标、版本的评论
        if (path.equals("/admin/comments/for-model")) {
            if ("GET".equals(method)) {
                commentsForModel(req, res);
            } else {
                respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            }
            return;
        }

        // /admin/policy —— 权限策略。单例文档，GET 读 / PUT 写
        if (path.equals("/admin/policy")) {
            switch (method) {
                case "GET" -> getPolicy(req, res);
                case "PUT" -> savePolicy(req, res);
                default -> respond(res, 405, error("method", "只支持 GET / PUT",
                        java.util.Map.of()));
            }
            return;
        }

        // /admin/policy/structure —— 结构化改写规则（表单模式，ADR-0021）
        //
        // 只把「改好的文档」返回，**不保存** —— 用户还要点「保存并生效」。
        // 与本体/模型的表单模式同一个原则：表单操作不直接写版本。
        if (path.equals("/admin/policy/structure")) {
            if ("POST".equals(method)) {
                policyStructure(req, res);
            } else {
                respond(res, 405, error("method", "只支持 POST", java.util.Map.of()));
            }
            return;
        }

        // /admin/policy/check —— 试算：这个身份能不能查这个资源
        if (path.equals("/admin/policy/check")) {
            if ("POST".equals(method)) {
                checkPolicy(req, res);
            } else {
                respond(res, 405, error("method", "只支持 POST", java.util.Map.of()));
            }
            return;
        }

        // /admin/models/{name} —— DELETE 废弃一个模型（软删除）
        if (path.matches("/admin/models/[^/]+") && "DELETE".equals(method)) {
            deleteModel(req, res, path.split("/")[3]);
            return;
        }

        // /admin/models/{name}/versions
        if (path.matches("/admin/models/[^/]+/versions")) {
            String name = path.split("/")[3];
            if ("GET".equals(method)) {
                listVersions(req, res, name);
            } else if ("POST".equals(method)) {
                createDraft(req, res, name);
            } else {
                respond(res, 405, error("method", "只支持 GET / POST", java.util.Map.<String, Object>of()));
            }
            return;
        }

        // /admin/versions/{id}[/action]
        if (path.startsWith("/admin/versions/")) {
            String[] parts = path.substring("/admin/versions/".length()).split("/");
            long id;
            try {
                id = Long.parseLong(parts[0]);
            } catch (NumberFormatException e) {
                respond(res, 400, error("bad_request", "版本 id 不是数字", java.util.Map.<String, Object>of()));
                return;
            }
            String action = parts.length > 1 ? parts[1] : "";
            switch (action) {
                case "" -> {
                    if ("GET".equals(method)) {
                        getVersion(req, res, id);
                    } else if ("PUT".equals(method)) {
                        updateDraft(req, res, id);
                    } else {
                        respond(res, 405, error("method", "只支持 GET / PUT", java.util.Map.<String, Object>of()));
                    }
                }
                case "publish" -> {
                    if ("POST".equals(method)) {
                        publish(req, res, id);
                    } else {
                        respond(res, 405, error("method", "只支持 POST", java.util.Map.<String, Object>of()));
                    }
                }
                case "lint" -> lint(req, res, id);
                case "preview" -> preview(req, res, id);
                case "impact" -> impact(req, res, id);
                case "concepts" -> editConcepts(req, res, id);
                // 结构化读写（表单模式，ADR-0021）
                case "structure" -> modelStructure(req, res, id);
                // 血缘（L3.1）。只读，草稿与已发布版本都能看 ——
                // 「改了会影响谁」在**编辑时**最需要，等发布完再问就晚了
                case "lineage" -> lineage(req, res, id);
                default -> respond(res, 404, error("not_found", "未知操作：" + action, java.util.Map.<String, Object>of()));
            }
            return;
        }

        respond(res, 404, error("not_found", "未知路径：" + path, java.util.Map.<String, Object>of()));
    }

    // ────────────────────────────────────────────────────────
    // 模型
    // ────────────────────────────────────────────────────────

    /**
     * 列模型。
     *
     * <h2>支持服务端分页</h2>
     *
     * <p>此前返回全部，前端自己切片。三个模型时无所谓，三十个时
     * 每次打开列表页都要拉三十个模型的完整统计 —— 而那些统计
     * 每一条都要查一次「有没有发布版本」。
     *
     * <p>不带 {@code page} 时行为不变（返回全部）—— 兼容老前端，
     * 也让「列表页之外的地方要全部模型」这种用法继续可用。
     *
     * <h2>搜索在服务端做</h2>
     *
     * <p>前端筛选只能筛「已经拿到的」。分页之后已经拿到的只有一页，
     * 那样搜「retail」会搜不到第 3 页的模型 —— 一个只在部分数据上
     * 生效的搜索比没有搜索更糟。
     */
    private void listModels(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var q = decodedQueryParams(req);
        String keyword = q.get("q");
        String status = q.get("status");

        ObjectNode out = JSON.createObjectNode();
        ArrayNode arr = out.putArray("models");
        // 一次聚合查出所有模型的统计 —— 逐模型查就是 N+1
        var stats = store.statsByModelId();
        var all = store.listModels();

        // 先算总览统计（在筛选之前）—— 统计条展示的永远是全量，
        // 筛选后的数字没有意义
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

        // 筛选
        var filtered = new java.util.ArrayList<ModelStore.ModelSummary>();
        for (var m : all) {
            var st = stats.getOrDefault(m.id(), ModelStore.ModelStats.empty());
            boolean pub = store.published(m.id()).isPresent();
            if (keyword != null && !keyword.isBlank()) {
                String k = keyword.trim().toLowerCase(java.util.Locale.ROOT);
                boolean hit = m.name().toLowerCase(java.util.Locale.ROOT).contains(k)
                        || (m.description() != null
                            && m.description().toLowerCase(java.util.Locale.ROOT).contains(k));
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

        int page = intParam(q, "page", 0);
        int size = intParam(q, "size", 0);
        java.util.List<ModelStore.ModelSummary> shown = filtered;
        if (page > 0 && size > 0) {
            int from = Math.min((page - 1) * size, filtered.size());
            int to = Math.min(from + size, filtered.size());
            shown = filtered.subList(from, to);
            out.put("page", page);
            out.put("size", size);
        }
        out.put("total", filtered.size());
        out.put("totalAll", all.size());
        ObjectNode totals = out.putObject("totals");
        totals.put("published", totalPublished);
        totals.put("unpublished", totalUnpublished);
        totals.put("pending", totalPending);

        for (var m : shown) {
            ObjectNode o = arr.addObject();
            o.put("id", m.id());
            o.put("name", m.name());
            o.put("description", m.description());
            // 顺带报「有没有发布版本」—— 前端据此决定能不能点「查询」
            var pub = store.published(m.id());
            o.put("published", pub.isPresent());
            pub.ifPresent(v -> {
                o.put("publishedVersion", v.versionNo());
                o.put("publishedVersionId", v.id());
            });
            var st = stats.getOrDefault(m.id(), ModelStore.ModelStats.empty());
            o.put("versionCount", st.versionCount());
            // 有草稿 = 有没发布出去的改动。列表页据此标「待发布」
            o.put("draftCount", st.draftCount());
            if (st.lastPublishedAt() != null) {
                o.put("lastPublishedAt", st.lastPublishedAt().toInstant().toString());
            }
            if (st.lastUpdatedBy() != null) {
                o.put("lastUpdatedBy", st.lastUpdatedBy());
            }
        }
        respond(res, 200, out);
    }

    /**
     * 新建模型。
     *
     * <p><b>同时建一个空草稿</b> —— 与本体同一个道理（见 createOntology）。
     * 只建模型行的话，详情页打开后没有任何版本，用户既不能编辑也不能发布，
     * 只能再点一次「＋ 新草稿」猜一下该做什么。
     */
    private void createModel(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String name = text(body, "name");
        String description = text(body, "description");
        long id = store.createModel(name, description);

        String by = textOr(body, "by", "anonymous");
        // 空模型：一个占位数据集，让「体检」与「预览」有东西可看。
        // 名字与 source 都写得很显眼，不填就发布会被表校验拦下。
        String initial = "version: \"0.3.0.dev0\"\n"
                + "name: " + name + "\n"
                + (description == null
                        ? "" : "description: " + yamlScalar(description) + "\n")
                + "datasets:\n"
                + "  - name: placeholder\n"
                + "    source: your_schema.your_table\n"
                + "    primary_key: [id]\n"
                + "    fields:\n"
                + "      - name: id\n"
                + "        expression: {sql: id}\n";
        long draftId = store.createDraft(id, initial, by).id();

        respond(res, 201, java.util.Map.<String, Object>of(
                "id", id, "name", name, "draftId", draftId));
    }

    private void listVersions(AdminRequest req, AdminResponse res, String modelName) throws IOException, SQLException {
        var model = store.findModelByName(modelName).orElse(null);
        if (model == null) {
            respond(res, 404, error("not_found", "模型不存在：" + modelName, java.util.Map.<String, Object>of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("modelId", model.id());
        out.put("modelName", model.name());
        ArrayNode arr = out.putArray("versions");
        for (var v : store.listVersions(model.id())) {
            ObjectNode o = arr.addObject();
            o.put("id", v.id());
            o.put("versionNo", v.versionNo());
            o.put("status", v.status().name());
            o.put("rev", v.rev());
            o.put("createdBy", v.createdBy());
            o.put("updatedBy", v.updatedBy());
            // 不在这里返回 doc —— 列表可能很长，内容单独取
        }
        respond(res, 200, out);
    }

    private void createDraft(AdminRequest req, AdminResponse res, String modelName) throws IOException, SQLException {
        var model = store.findModelByName(modelName).orElse(null);
        if (model == null) {
            respond(res, 404, error("not_found", "模型不存在：" + modelName, java.util.Map.<String, Object>of()));
            return;
        }
        JsonNode body = readBody(req);
        String doc = text(body, "doc");
        String by = textOr(body, "by", "anonymous");
        var v = store.createDraft(model.id(), doc, by);
        respond(res, 201, versionBody(v));
    }

    private void getVersion(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.<String, Object>of()));
            return;
        }
        respond(res, 200, versionBody(v));
    }

    private void updateDraft(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String doc = text(body, "doc");
        int rev = body.hasNonNull("rev") ? body.get("rev").asInt()
                : Integer.MIN_VALUE;
        String by = textOr(body, "by", "anonymous");
        var v = store.updateDraft(id, doc, rev, by);
        respond(res, 200, versionBody(v));
    }

    private void publish(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String by = textOr(body, "by", "anonymous");
        String note = textOr(body, "note", null);
        // 发布前拦「概念归属指向本体里不存在的概念」。
        //
        // 这类配置不会报错：编译期闭包展开退化成恒等变换，查询照跑，
        // 只是「筛父概念自动含子类型」悄悄失效。用户拿到「只筛了一个值」的
        // 结果却以为是整棵子树 —— 正是本项目一直在防的那类失败。
        //
        // 放在发布这一步而不是存草稿：草稿可以带着这个错误存在（用户在改），
        // 但**不能**带着它生效。
        var version = store.byId(id).orElseThrow(
                () -> new IllegalArgumentException("版本不存在：" + id));
        var model = ModelStore.validate(version.doc());
        // 空本体 = 没有本体，不校验（由 ConceptReferences.dangling 统一处理）
        // 概念检查只在「本体能力已启用」时做 —— 见 conceptCheckEnabled 的注释。
        // 传空集给 dangling 会让它按「空本体」处理，那是错的：
        // 空概念集在概念检查启用时意味着「声明了概念就是悬空」。
        var dangling = !conceptCheckEnabled
                ? java.util.List.<com.cairn.spec.ossie.ConceptReferences.Reference>of()
                : com.cairn.spec.ossie.ConceptReferences.dangling(
                        model, activeOntology.concepts());
        if (!dangling.isEmpty()) {
            ObjectNode out = JSON.createObjectNode();
            out.put("status", "error");
            out.put("code", "dangling_concept");
            out.put("message", "模型里有字段挂在生效本体中不存在的概念上。"
                    + "发布出去后，按这些概念筛选不会展开子类型 —— "
                    + "查询照常返回，但结果是「只筛了这一个值」，不是整棵子树。");
            ArrayNode arr = out.putArray("fields");
            for (var r : dangling) {
                ObjectNode n = arr.addObject();
                n.put("field", r.name());
                n.put("concept", model.datasets().get(r.dataset())
                        .field(r.field()).concept());
            }
            ObjectNode hint = out.putObject("hint");
            hint.put("fix", "先在「本体」里定义这些概念并发布，或把字段的归属"
                    + "改成本体中已有的概念。");
            hint.put("bypass", "确实要发布，请先修好概念归属；这不能绕过 —— "
                    + "绕过等于发布一个会静默出错的模型。");
            respond(res, 422, out);
            return;
        }

        // 发布前校验 source 指向的物理表真实存在。
        //
        // 之前这个问题要到**有人真的查询**才暴露：source 拼错时，模型加载、
        // lint、发布三道都不报错，直到执行 SQL 才炸。那意味着「发布成功」
        // 和「能用」之间有个没人知道的缝。
        //
        // **连不上库时跳过而不是拒绝**：发布本身只写配置库，不需要业务库。
        // 把「没配数据源」当成校验失败，会把一次正常发布卡在一个
        // 跟发布无关的问题上。但跳过时要在响应里说清楚「没验」，见下。
        var tableCheck = checkTables(model);
        if (!tableCheck.ok()) {
            ObjectNode out = JSON.createObjectNode();
            out.put("status", "error");
            out.put("code", "missing_table");
            out.put("message", "模型里有表在业务库里不存在。发布出去后，"
                    + "任何用到它的查询都会在执行时失败（报 table doesn't exist）。");
            // 明细放 details 里 —— 与其它端点的错误响应约定一致
            // （前端 http.ts 只把 details 传给调用方，顶层字段会被丢掉）。
            ObjectNode details = out.putObject("details");
            ArrayNode arr = details.putArray("missing");
            for (var m : tableCheck.missing()) {
                ObjectNode n = arr.addObject();
                n.put("dataset", m.dataset());
                n.put("source", m.source());
            }
            details.put("fix", "检查 source 是否拼错、库/schema 名是否正确，"
                    + "或者迁移是否还没在业务库执行。");
            details.put("checkedAgainst", "CAIRN_JDBC_URL 指向的那个库");
            respond(res, 422, out);
            return;
        }

        // 闭包表校验。与表存在性分开报：它是一张**由外部作业维护的冗余索引**，
        // 问题形态与「表拼错了」完全不同 —— 后者一查就挂，前者只是让结果变小，
        // 而且不报错。用户看到「表都在」时不会想到「闭包表没刷新」。
        var closureCheck = checkClosureTables(model);
        if (!closureCheck.ok()) {
            ObjectNode out = JSON.createObjectNode();
            out.put("status", "error");
            out.put("code", "closure_table_broken");
            out.put("message", "层级关系声明的闭包表不完整。发布出去后，"
                    + "按层级筛选会返回偏小的数字 —— 不报错，只是漏掉一部分。");
            ObjectNode details = out.putObject("details");
            ArrayNode arr = details.putArray("problems");
            for (var p : closureCheck.problems()) {
                ObjectNode n = arr.addObject();
                n.put("relationship", p.relationship());
                n.put("kind", p.kind().name());
                n.put("detail", p.detail());
                n.put("fix", p.fix());
            }
            details.put("fix", "重跑闭包表刷新作业；确认每个节点都有自反行。"
                    + "或者去掉关系上的 closure 声明，改走递归。");
            respond(res, 422, out);
            return;
        }

        // 校验通过 / 跳过时，把「到底验了没有」带给前端。
        // 跳过了却不说，用户会以为验过 —— 那正是本项目在防的「看起来正常」。
        java.util.Map<String, Object> checkNote;
        if (tableCheck.skipped()) {
            checkNote = java.util.Map.of("skipped", true, "reason", tableCheck.reason());
        } else {
            checkNote = java.util.Map.of("skipped", false,
                    "checkedDatasets", model.datasets().size());
        }
        // 闭包表也要说清验没验 —— 与表存在性同一个理由：
        // 跳过了却不说，用户会以为验过。

        store.publish(id, by, note);
        var v = store.byId(id).orElseThrow();
        var resp = versionBody(v);
        resp.set("tableCheck", JSON.valueToTree(checkNote));
        if (!model.relationships().stream().anyMatch(r -> r.hasClosure())) {
            resp.put("closureCheck", "none");
        } else if (closureCheck.skipped()) {
            resp.set("closureCheck", JSON.valueToTree(java.util.Map.of(
                    "skipped", true, "reason", closureCheck.reason())));
        } else {
            // 「验过了」不能只说通过 —— 必须说清**验到哪一步**。
            // 三项可独立判定的性质（表在、自反行齐、节点全覆盖）都过了，
            // 但仍然证明不了「展开到任意深度」：只存直接父子关系的闭包表
            // 三项全过，却会在深层节点上算出偏小的数字，且不报错。
            // 实测（Doris 2.1.7）：这种表筛 d1 全树返回 170，真值 210。
            resp.set("closureCheck", JSON.valueToTree(java.util.Map.of(
                    "skipped", false,
                    "checkedRelationships", model.relationships().stream()
                            .filter(r -> r.hasClosure()).count(),
                    "verified", java.util.List.of("table_exists", "reflexive_rows", "node_coverage"),
                    "unverifiable", "闭包是否展开到任意深度。只存直接父子关系的闭包表"
                            + "也能通过上面三项检查，但深层节点会算出偏小的数字 ——"
                            + "刷新作业必须存任意深度的祖孙关系")));
        }
        respond(res, 200, resp);
    }

    private ObjectNode versionBody(ModelVersion v) {
        ObjectNode o = JSON.createObjectNode();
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

    // ────────────────────────────────────────────────────────
    // 本体（ADR-0014）
    // ────────────────────────────────────────────────────────

    /**
     * 废弃一个模型（软删除）。
     *
     * <p>只标记，不硬删 —— {@code cairn_model_release} 里的发布历史是
     * 回溯事故的唯一证据（见 {@code ModelStore.delete}）。
     */
    /**
     * 校验闭包表真的展开完整。
     *
     * <p>按数据源分别验：一张连接只看得见它自己那个库，拿 A 库的连接去查
     * B 库的闭包表，会把存在的表报成「查不了」。
     */
    private ClosureTableCheck.Result checkClosureTables(SemanticModel model) {
        if (businessConn != null) {
            return checkPerDatasource(model,
                    (datasets, c) -> ClosureTableCheck.checkDatasets(model, datasets, c.conn()),
                    ClosureTableCheck.Result::skip);
        }
        java.sql.Connection conn = null;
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

    /** 校验 source 指向的表存在。按数据源分批，理由见 {@link #checkClosureTables}。 */
    private TableExistenceCheck.Result checkTables(SemanticModel model) {
        if (businessConn != null) {
            return checkPerDatasource(model,
                    (datasets, c) -> TableExistenceCheck.checkDatasets(
                            datasets, c.conn(), c.dialect()),
                    TableExistenceCheck.Result::skip);
        }
        java.sql.Connection conn = null;
        try {
            conn = tableCheckConn.call();
            return TableExistenceCheck.check(model, conn,
                    com.cairn.spec.emit.SqlDialect.of(defaultDialect));
        } catch (Exception e) {
            // 连不上：跳过，不拒绝。理由见 publish 里的注释
            log.warn("发布前表校验跳过：{}", e.getMessage());
            return TableExistenceCheck.Result.skip(
                    "连接业务库失败，未校验表是否存在：" + e.getMessage());
        } finally {
            closeQuietly(conn);
        }
    }

    /**
     * 多数据源下按来源分组校验，把各批结论合成一个。
     *
     * <p>合成规则：任一批**真的发现问题**就拒绝；只有全部都没发现问题、
     * 且有一部分跳过时才报跳过 —— 因为「验了一半」和「全验过」是两个结论，
     * 不能让跳过的那半被「全验过」盖住。
     */
    private <R> R checkPerDatasource(
            SemanticModel model,
            java.util.function.BiFunction<java.util.Collection<
                    com.cairn.spec.model.Dataset>, DatasourceConn, R> checkOne,
            java.util.function.Function<String, R> skip) {
        java.util.List<String> skippedSources = new java.util.ArrayList<>();
        java.util.List<R> results = new java.util.ArrayList<>();
        for (var e : groupByDatasource(model).entrySet()) {
            java.sql.Connection conn = null;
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

    /**
     * 把各批结论合成一个。
     *
     * <p>合成的规则只有一条：**跳过不能盖住发现问题**。有一批查出问题就整体算失败；
     * 全部通过但有一批跳过，就整体算「部分没验」并说清是哪个数据源。
     */
    @SuppressWarnings("unchecked")
    private <R> R merge(java.util.List<R> results, java.util.List<String> skippedSources,
                        java.util.function.Function<String, R> skip) {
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

    /**
     * 数据源名 → 方言。**每个数据源可能不同**（一个模型跨 MySQL 与 PG），
     * 而 {@code source} 的切分方式由方言决定：PG 的两段是 schema.table，
     * MySQL 的两段是 db.table。用错会拿错段去比，把存在的表报成不存在。
     */
    private com.cairn.spec.emit.SqlDialect dialectOfDatasource(String name) {
        if (businessDialect == null) {
            return com.cairn.spec.emit.SqlDialect.of(defaultDialect);
        }
        String d = businessDialect.apply(name);
        return d == null ? com.cairn.spec.emit.SqlDialect.of(defaultDialect)
                : com.cairn.spec.emit.SqlDialect.of(d);
    }

    /** 一条连接 + 它那个数据源的方言。 */
    private record DatasourceConn(java.sql.Connection conn,
                                  com.cairn.spec.emit.SqlDialect dialect) {
    }

    private static void closeQuietly(java.sql.Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (java.sql.SQLException ignored) {
                // 关闭失败不影响结论
            }
        }
    }

    /** 按 {@code source} 的第一段把 dataset 分给各自的数据源。 */
    private static java.util.Map<String, java.util.List<com.cairn.spec.model.Dataset>>
            groupByDatasource(SemanticModel model) {
        var out = new java.util.LinkedHashMap<String, java.util.List<
                com.cairn.spec.model.Dataset>>();
        for (var ds : model.datasets().values()) {
            out.computeIfAbsent(
                    com.cairn.exec.DataSourceConfig.datasourceOf(ds.source()),
                    k -> new java.util.ArrayList<>()).add(ds);
        }
        return out;
    }

    private void deleteModel(AdminRequest req, AdminResponse res, String name) throws IOException, SQLException {
        var model = store.findModelByName(name).orElse(null);
        if (model == null) {
            respond(res, 404, error("not_found", "模型不存在：" + name, java.util.Map.of()));
            return;
        }
        // 已经发布过的模型删之前要说清后果：/query 会开始返回 409。
        var published = store.published(model.id()).isPresent();
        try {
            store.delete(model.id());
        } catch (IllegalArgumentException e) {
            respond(res, 409, error("cannot_delete", e.getMessage(), java.util.Map.of()));
            return;
        }
        log.info("模型已废弃：{}{}", name, published ? "（曾被发布，/query 将返回 409）" : "");
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "deleted");
        out.put("name", name);
        out.put("wasPublished", published);
        if (published) {
            out.put("note", "这个模型曾被发布。所有用它查询的请求现在会收到 "
                    + "409 model_not_published。发布历史仍保留在数据库里。");
        }
        respond(res, 200, out);
    }

    /**
     * 废弃一个本体（软删除）。
     *
     * <p>**正在生效的本体不能删** —— 删掉会让按概念筛选静默不展开子类型。
     * 那是不可见的失败，与「删模型后查询报 409」完全不同。
     */
    private void deleteOntology(AdminRequest req, AdminResponse res, String name) throws IOException, SQLException {
        var summary = ontologies.findByName(name).orElse(null);
        if (summary == null) {
            respond(res, 404, error("not_found", "本体不存在：" + name, java.util.Map.of()));
            return;
        }
        Long activeId = conceptCheckEnabled
                ? ontologies.latestPublished().map(OntologyStore.OntologySummary::id).orElse(null)
                : null;
        try {
            ontologies.delete(summary.id(), activeId);
        } catch (IllegalArgumentException e) {
            respond(res, 409, error("cannot_delete", e.getMessage(), java.util.Map.of()));
            return;
        }
        log.info("本体已废弃：{}", name);
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "deleted");
        out.put("name", name);
        respond(res, 200, out);
    }

    private void listOntologies(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        // 哪个本体现在生效。**必须标出来** —— 多个本体可以各自发布，
        // 但查询只用其中一个（最近发布那个）。不标的话，用户看到两个
        // 「已发布」，不知道哪个的概念层级在起作用。
        var active = conceptCheckEnabled ? ontologies.latestPublished().orElse(null) : null;

        ObjectNode out = JSON.createObjectNode();
        out.put("activeOntologyId", active == null ? null : active.id());
        out.put("activeOntologyName", active == null ? null : active.name());
        ArrayNode arr = out.putArray("ontologies");
        var stats = ontologies.statsByOntologyId();
        for (var o : ontologies.list()) {
            ObjectNode n = arr.addObject();
            n.put("id", o.id());
            n.put("name", o.name());
            n.put("description", o.description());
            var pub = ontologies.published(o.id());
            n.put("published", pub.isPresent());
            pub.ifPresent(v -> {
                n.put("publishedVersion", v.versionNo());
                n.put("publishedVersionId", v.id());
            });
            // 生效标记。与「已发布」是两件事：已发布 = 有生效版本；
            // 生效 = 当前查询编译用的就是它。
            n.put("active", active != null && active.id() == o.id());
            var st = stats.get(o.id());
            n.put("versionCount", st == null ? 0 : st.versionCount());
            n.put("draftCount", st == null ? 0 : st.draftCount());
            if (st != null && st.lastPublishedAt() != null) {
                n.put("lastPublishedAt", st.lastPublishedAt().toInstant().toString());
            }
            if (st != null && st.lastUpdatedBy() != null) {
                n.put("lastUpdatedBy", st.lastUpdatedBy());
            }
            n.put("conceptCount", st == null ? 0 : st.conceptCount());
        }
        respond(res, 200, out);
    }

    /**
     * 新建本体。
     *
     * <p><b>同时建一个空草稿。</b> 只建本体行的话，详情页打开后
     * 「版本列表」是空的 —— 没有可编辑、可发布的东西，用户看到的是一个
     * 打不开的空页面。模型那边一开始就是这么做的（{@code ModelStore.seed}），
     * 本体漏了这一步。
     */
    private void createOntology(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String name = text(body, "name");
        String description = textOr(body, "description", null);
        long id = ontologies.create(name, description);

        String by = textOr(body, "by", "anonymous");
        String initial = "name: " + name + "\n"
                + (description == null
                        ? "" : "description: " + yamlScalar(description) + "\n")
                + "ontology: []\n";
        long draftId = ontologies.createDraft(id, initial, by).id();

        respond(res, 201, java.util.Map.<String, Object>of(
                "id", id, "name", name, "draftId", draftId));
    }

    /**
     * 把一段文字写成 YAML 标量。
     *
     * <p>中文描述常含 {@code :}、{@code #}、{@code -}，直接拼进 YAML 会
     * 被当成键或注释，导致「新建本体成功，打开却解析失败」。用双引号 +
     * 转义是最省事的正确做法。
     */
    private static String yamlScalar(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\"";
    }

    private void listOntologyVersions(AdminRequest req, AdminResponse res, String name)
            throws IOException, SQLException {
        var o = ontologies.findByName(name).orElse(null);
        if (o == null) {
            respond(res, 404, error("not_found", "本体不存在：" + name, java.util.Map.of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("ontologyId", o.id());
        out.put("ontologyName", o.name());
        ArrayNode arr = out.putArray("versions");
        for (var v : ontologies.versions(o.id())) {
            ObjectNode n = arr.addObject();
            n.put("id", v.id());
            n.put("versionNo", v.versionNo());
            n.put("status", v.status().name());
            n.put("rev", v.rev());
            n.put("createdBy", v.createdBy());
            n.put("updatedBy", v.updatedBy());
        }
        respond(res, 200, out);
    }

    private void createOntologyDraft(AdminRequest req, AdminResponse res, String name)
            throws IOException, SQLException {
        var o = ontologies.findByName(name).orElse(null);
        if (o == null) {
            respond(res, 404, error("not_found", "本体不存在：" + name, java.util.Map.of()));
            return;
        }
        JsonNode body = readBody(req);
        var v = ontologies.createDraft(o.id(), text(body, "doc"),
                textOr(body, "by", "anonymous"));
        respond(res, 201, ontologyVersionBody(v));
    }

    private void getOntologyVersion(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = ontologies.versionById(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "本体版本不存在", java.util.Map.of()));
            return;
        }
        respond(res, 200, ontologyVersionBody(v));
    }

    private void updateOntologyDraft(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        JsonNode body = readBody(req);
        int rev = body.hasNonNull("rev") ? body.get("rev").asInt() : Integer.MIN_VALUE;
        var v = ontologies.updateDraft(id, text(body, "doc"), rev,
                textOr(body, "by", "anonymous"));
        respond(res, 200, ontologyVersionBody(v));
    }

    /**
     * 结构化读写本体（表单模式，ADR-0021）。
     *
     * <pre>
     *   GET  /ontology-versions/{id}/structure
     *        → {concepts:[...], unsupported:[...], name, description}
     *   POST /ontology-versions/{id}/structure
     *        {concepts:[...], rev:N, by:"..."}
     *        → 改好的 doc + 新 rev（**不保存**，用户还要点保存）
     * </pre>
     *
     * <h2>为什么 POST 不直接保存</h2>
     *
     * <p>与概念归属编辑（ADR-0015）同一个原则：表单操作返回**改好的文档**，
     * 用户的改动先落在编辑器里。自动保存会让「点一下删除」变成一次版本写入。
     *
     * <h2>保真</h2>
     *
     * <p>以原始文档的 JSON 树为基准改，未知字段（{@code identify_by}、
     * {@code derived_by}、{@code ai_context}…）原样保留 ——
     * 见 {@link com.cairn.ontology.OntologyDocumentTree}。
     */
    private void ontologyStructure(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = ontologies.versionById(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "本体版本不存在", java.util.Map.of()));
            return;
        }
        String method = req.method();
        if ("GET".equals(method)) {
            ObjectNode out = JSON.createObjectNode();
            try {
                var tree = com.cairn.ontology.OntologyDocumentTree.parse(v.doc());
                ArrayNode arr = out.putArray("concepts");
                for (var c : com.cairn.ontology.OntologyDocumentTree.concepts(tree)) {
                    ObjectNode n = arr.addObject();
                    n.put("concept", c.concept());
                    n.put("type", c.type());
                    if (c.description() != null) {
                        n.put("description", c.description());
                    }
                    ArrayNode ext = n.putArray("extends");
                    c.extends_().forEach(ext::add);
                    ArrayNode requiresArr = n.putArray("requires");
                    c.requires().forEach(requiresArr::add);
                }
                out.put("rev", v.rev());
                out.put("status", v.status().name());
                // 表单覆盖不到的字段：明说出来，让用户知道要去 YAML 模式改。
                // 不能「表单里没有 = 不存在」—— 那会让用户以为内容丢了。
                ArrayNode unsupported = out.putArray("unsupported");
                collectUnsupportedKeys(tree, unsupported);
            } catch (IllegalArgumentException e) {
                respond(res, 400, error("bad_doc",
                        "这份文档无法用表单编辑：" + e.getMessage()
                                + "。请切到 YAML 模式修正后再回来。", java.util.Map.of()));
                return;
            }
            respond(res, 200, out);
            return;
        }

        if (!"POST".equals(method)) {
            respond(res, 405, error("method", "只支持 GET / POST", java.util.Map.of()));
            return;
        }
        if (!v.status().equals(com.cairn.runtime.config.ModelVersion.Status.DRAFT)) {
            respond(res, 409, error("not_draft",
                    "已发布的版本不可修改 —— 请新建一个草稿。", java.util.Map.of()));
            return;
        }

        JsonNode body = readBody(req);
        int rev = body.hasNonNull("rev") ? body.get("rev").asInt() : Integer.MIN_VALUE;
        if (rev != v.rev()) {
            ObjectNode out = error("conflict",
                    "版本已被他人修改（期望 rev=" + rev + "，实际 rev=" + v.rev()
                            + "）。请刷新后重试。", java.util.Map.of());
            ObjectNode details = out.putObject("details");
            details.put("expectedRev", rev);
            details.put("actualRev", v.rev());
            respond(res, 409, out);
            return;
        }

        List<com.cairn.ontology.OntologyDocumentTree.ConceptView> concepts = new ArrayList<>();
        JsonNode arr = body.get("concepts");
        if (arr == null || !arr.isArray()) {
            respond(res, 400, error("bad_request", "concepts 必须是数组", java.util.Map.of()));
            return;
        }
        for (JsonNode n : arr) {
            ArrayNode ext = new ObjectMapper().createArrayNode();
            if (n.get("extends") instanceof ArrayNode e) {
                ext = e;
            }
            // description 是**可选**的 —— 用 textOr 而不是 text，
            // 后者对空值抛「缺少字段」。删掉一句说明不该让整个保存失败。
            concepts.add(com.cairn.ontology.OntologyDocumentTree.ConceptView.of(
                    text(n, "concept"),
                    textOr(n, "type", null),
                    toStrList(ext),
                    textOr(n, "description", null)));
        }

        String newDoc;
        try {
            var tree = com.cairn.ontology.OntologyDocumentTree.parse(v.doc());
            newDoc = com.cairn.ontology.OntologyDocumentTree.write(
                    com.cairn.ontology.OntologyDocumentTree.replaceConcepts(tree, concepts));
        } catch (IllegalArgumentException e) {
            // 生成阶段就失败（概念重名、名字为空）—— 这是表单内容本身的错，
            // 必须当场拒绝，否则会产出一份坏文档。
            respond(res, 400, error("bad_structure", e.getMessage(), java.util.Map.of()));
            return;
        }

        // 校验生成结果。**校验失败不拒绝**，而是带上警告返回 ——
        // 用户在表单里改到一半（比如 A 的父概念还没建）时，
        // 拒绝会让他看不到自己刚改的东西，只能重来。
        // 这里是「提示」而不是「通过」：doc 还会（在保存时）被
        // OntologyStore.validate 再拦一次，坏文档进不了库。
        String problem = null;
        try {
            OntologyStore.validate(newDoc);
        } catch (IllegalArgumentException e) {
            problem = e.getMessage();
        }

        ObjectNode out = JSON.createObjectNode();
        out.put("doc", newDoc);
        out.put("rev", v.rev());
        if (problem == null) {
            out.put("note", "已生成新文档，尚未保存 —— 请检查后点保存");
        } else {
            // 明确告诉用户：能看能改，但现在这个状态不能保存
            out.put("problem", problem);
            out.put("note", "已生成新文档，但它现在还**不能保存** —— "
                    + "下面的问题修好之前，保存会被拒绝。");
        }
        respond(res, 200, out);
    }

    private static List<String> toStrList(ArrayNode arr) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (n.isTextual() && !n.asText().isBlank()) {
                out.add(n.asText());
            }
        }
        return out;
    }

    /**
     * 收集文档里表单**不支持编辑**的字段路径。
     *
     * <p>只报顶层与概念级的未知键 —— 那是最可能承载其它工具数据的地方。
     */
    private static void collectUnsupportedKeys(JsonNode tree, ArrayNode out) {
        java.util.Set<String> known = java.util.Set.of(
                "name", "description", "ontology");
        tree.fieldNames().forEachRemaining(f -> {
            if (!known.contains(f)) {
                out.add(f);
            }
        });
        JsonNode concepts = tree.get("ontology");
        if (concepts != null && concepts.isArray()) {
            java.util.Set<String> knownConcept = java.util.Set.of(
                    "concept", "type", "extends", "requires", "description");
            java.util.Set<String> extra = new java.util.LinkedHashSet<>();
            for (JsonNode c : concepts) {
                c.fieldNames().forEachRemaining(f -> {
                    if (!knownConcept.contains(f)) {
                        extra.add("ontology[].concept." + f);
                    }
                });
            }
            extra.forEach(out::add);
        }
    }

    /**
     * 预览：这份本体如果发布，会让哪些已发布模型变成悬空。
     *
     * <p>**只读**，不发布。前端在确认发布前调用它 —— 与模型页的
     * 「发布影响面」是同一个交互模式：先看后果，再点确认。
     *
     * <p>为什么必须能预览：只在发布后报告影响面，用户看到时已经生效了。
     * 那时他只能手忙脚乱去修模型，或者回滚 —— 而提前知道就能决定「先改模型」。
     */
    private void ontologyImpact(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        if (!"GET".equals(req.method())) {
            respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            return;
        }
        var v = ontologies.versionById(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "本体版本不存在", java.util.Map.of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        // 能否分析：没启用概念检查时，「没有影响」与「不检查」是两回事，
        // 前端要能区分 —— 把「不知道」显示成「没事」是最危险的。
        out.put("available", conceptCheckEnabled);
        if (!conceptCheckEnabled) {
            out.put("reason", "本体能力还没启用（还没有已发布的本体），"
                    + "概念归属不会被校验，这次发布也不会有悬空引用。");
            respond(res, 200, out);
            return;
        }
        try {
            var parsed = OntologyStore.toOntology(v.doc());
            var impact = com.cairn.spec.ossie.ConceptReferences.impactOnPublish(
                    publishedModels(), parsed.concepts());
            out.setAll(impactBody(impact));
        } catch (RuntimeException e) {
            // 文档解析不了：明确说「分析不了」，不说「没影响」
            out.put("available", false);
            out.put("reason", "本体文档无法解析，无法分析影响面：" + e.getMessage());
        }
        respond(res, 200, out);
    }

    private void publishOntology(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        // 只支持 POST —— 发布是写操作，不能因为 GET 就执行
        if (!"POST".equals(req.method())) {
            respond(res, 405, error("method", "只支持 POST", java.util.Map.of()));
            return;
        }
        ontologies.publish(id, textOr(readBody(req), "by", "anonymous"));
        var v = ontologies.versionById(id).orElseThrow();
        // 刷新生效本体 —— 不刷的话发布了也没生效，而用户以为生效了。
        // 那正是「看起来正常但实际没变」的失败模式。
        //
        // 影响面：新本体会让哪些已发布模型变成悬空。
        // **这是报告，不是拦截** —— 见 ADR-0019。
        // 拦截会让两个独立版本的聚合根互相卡死：一个不再维护的模型
        // 能永久锁住某个概念，而紧急修复却被别人排期。
        var impact = new java.util.LinkedHashMap<String,
                java.util.List<com.cairn.spec.ossie.ConceptReferences.Reference>>();
        try {
            var parsed = OntologyStore.toOntology(v.doc());
            // 计算影响面用**即将生效**的本体，不是旧的 activeOntology；
            // 否则报告的还是上一版的状态，没有意义。
            if (conceptCheckEnabled) {
                impact.putAll(com.cairn.spec.ossie.ConceptReferences.impactOnPublish(
                        publishedModels(), parsed.concepts()));
            }
            activeOntology = parsed;
            conceptCheckEnabled = true;

            if (impact.isEmpty()) {
                log.info("本体已生效：v{}（{} 个概念，{} 个有子类型），"
                                + "没有已发布模型受影响",
                        v.versionNo(), activeOntology.concepts().size(),
                        activeOntology.conceptsWithChildren());
            } else {
                int fields = impact.values().stream().mapToInt(java.util.List::size).sum();
                // WARN 而不是 INFO —— 线上模型静默失效是危险信号，
                // 被默认日志级别藏起来就等于没说（ADR-0012）
                log.warn("本体已生效：v{}，但 **{} 个已发布模型共 {} 个字段**变成了悬空引用 —— "
                                + "按这些概念筛选将不再展开子类型，但查询不会报错。"
                                + "涉及模型：{}",
                        v.versionNo(), impact.size(), fields, impact.keySet());
            }
            // 查询服务也换掉 —— 否则界面上「已发布」，查询里没生效
            ontologyListener.accept(activeOntology);
        } catch (RuntimeException e) {
            log.error("本体发布后解析失败：{}", e.getMessage(), e);
            respond(res, 500, error("bad_ontology",
                    "本体已存库，但生效时解析失败：" + e.getMessage(),
                    java.util.Map.of()));
            return;
        }

        // 响应里带影响面：前端可以把它显示成「这次发布会破坏 N 个模型」，
        // 让用户知道发布后的后果 —— 同样不拦，只告知。
        respond(res, 200, ontologyPublishBody(v, impact));
    }

    /** 本体发布的响应体：版本信息 + 影响面（不拦截，只报告）。 */
    private ObjectNode ontologyPublishBody(
            com.cairn.runtime.config.OntologyStore.OntologyVersion v,
            java.util.Map<String, java.util.List<com.cairn.spec.ossie.ConceptReferences.Reference>>
                    impact) {
        ObjectNode out = ontologyVersionBody(v);
        out.setAll(impactBody(impact));
        return out;
    }

    /**
     * 影响面的 JSON 形态。预览与发布共用同一份 —— 两边字段名不一致
     * 会让前端写两套解析，也就迟早会有一边漏更新。
     */
    private ObjectNode impactBody(
            java.util.Map<String, java.util.List<com.cairn.spec.ossie.ConceptReferences.Reference>>
                    impact) {
        ObjectNode out = JSON.createObjectNode();
        ArrayNode affected = out.putArray("affectedModels");
        int total = 0;
        for (var e : impact.entrySet()) {
            ObjectNode m = affected.addObject();
            m.put("model", e.getKey());
            ArrayNode fields = m.putArray("fields");
            for (var r : e.getValue()) {
                ObjectNode f = fields.addObject();
                f.put("dataset", r.dataset());
                f.put("field", r.field());
                f.put("concept", r.concept());
            }
            total += e.getValue().size();
        }
        out.put("affectedFieldCount", total);
        if (total > 0) {
            out.put("warning", "这次发布让 " + impact.size() + " 个已发布模型的 "
                    + total + " 个字段变成悬空引用。按这些概念筛选将不再展开子类型，"
                    + "但查询不会报错 —— 请尽快修模型，或恢复被删除的概念。");
        }
        return out;
    }

    private ObjectNode ontologyVersionBody(OntologyStore.OntologyVersion v) {
        ObjectNode o = JSON.createObjectNode();
        o.put("id", v.id());
        o.put("ontologyId", v.ontologyId());
        o.put("versionNo", v.versionNo());
        o.put("status", v.status().name());
        o.put("rev", v.rev());
        o.put("createdBy", v.createdBy());
        o.put("updatedBy", v.updatedBy());
        o.put("doc", v.doc());
        return o;
    }

    /**
     * 给字段设置/清除概念归属。见 ADR-0015。
     *
     * <p>body：
     * <pre>
     *   {"changes": [{"dataset": "orders", "field": "dept", "concept": "Dept"}]}
     * </pre>
     * {@code concept} 为 null 表示清除。
     *
     * <p>**返回改好的 doc 文本，不自动保存** —— 用户仍然要点保存。
     * 自动保存会让「点了一下下拉」变成一次版本写入，而用户可能只是试试。
     */
    private void modelStructure(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.of()));
            return;
        }
        String method = req.method();
        if ("GET".equals(method)) {
            ObjectNode out = JSON.createObjectNode();
            try {
                var tree = com.cairn.spec.ossie.ModelDocumentTree.parse(v.doc());
                var view = com.cairn.spec.ossie.ModelDocumentTree.view(tree);
                out.setAll(modelViewBody(view));
                out.put("rev", v.rev());
                out.put("status", v.status().name());
                ArrayNode unsupported = out.putArray("unsupported");
                collectUnsupportedModelKeys(tree, unsupported);
            } catch (IllegalArgumentException e) {
                respond(res, 400, error("bad_doc",
                        "这份文档无法用表单编辑：" + e.getMessage()
                                + "。请切到 YAML 模式修正后再回来。", java.util.Map.of()));
                return;
            }
            respond(res, 200, out);
            return;
        }
        if (!"POST".equals(method)) {
            respond(res, 405, error("method", "只支持 GET / POST", java.util.Map.of()));
            return;
        }
        if (v.status() != ModelVersion.Status.DRAFT) {
            respond(res, 409, error("not_draft",
                    "已发布的版本不可修改 —— 请新建一个草稿。", java.util.Map.of()));
            return;
        }

        JsonNode body = readBody(req);
        int rev = body.hasNonNull("rev") ? body.get("rev").asInt() : Integer.MIN_VALUE;
        if (rev != v.rev()) {
            ObjectNode out = error("conflict",
                    "版本已被他人修改（期望 rev=" + rev + "，实际 rev=" + v.rev() + "）。请刷新后重试。",
                    java.util.Map.of());
            ObjectNode details = out.putObject("details");
            details.put("expectedRev", rev);
            details.put("actualRev", v.rev());
            respond(res, 409, out);
            return;
        }

        com.cairn.spec.ossie.ModelDocumentTree.ModelView view;
        try {
            view = parseModelView(body);
        } catch (IllegalArgumentException e) {
            respond(res, 400, error("bad_request", e.getMessage(), java.util.Map.of()));
            return;
        }

        String newDoc;
        try {
            var tree = com.cairn.spec.ossie.ModelDocumentTree.parse(v.doc());
            newDoc = com.cairn.spec.ossie.ModelDocumentTree.write(
                    com.cairn.spec.ossie.ModelDocumentTree.replace(tree, view));
        } catch (IllegalArgumentException e) {
            // 表单内容本身的错（重名、缺表达式）—— 当场拒绝
            respond(res, 400, error("bad_structure", e.getMessage(), java.util.Map.of()));
            return;
        }

        // 与本体那边一致：生成成功但**可能还不能保存**时，返回 doc + problem。
        // 用户在表单里改到一半（比如给关系指向一张还没建的表）不该看不到自己的编辑。
        String problem = null;
        try {
            ModelStore.validate(newDoc);
        } catch (IllegalArgumentException e) {
            problem = e.getMessage();
        }

        ObjectNode out = JSON.createObjectNode();
        out.put("doc", newDoc);
        out.put("rev", v.rev());
        if (problem == null) {
            out.put("note", "已生成新文档，尚未保存 —— 请检查后点保存");
        } else {
            out.put("problem", problem);
            out.put("note", "已生成新文档，但它现在还**不能保存** —— "
                    + "下面的问题修好之前，保存会被拒绝。");
        }
        respond(res, 200, out);
    }

    /** 把 ModelView 转成 JSON。GET 与 POST 共用一份形状。 */
    private ObjectNode modelViewBody(com.cairn.spec.ossie.ModelDocumentTree.ModelView view) {
        ObjectNode out = JSON.createObjectNode();
        out.put("name", view.name());
        if (view.description() != null) {
            out.put("description", view.description());
        }
        ArrayNode dsArr = out.putArray("datasets");
        for (var d : view.datasets()) {
            ObjectNode n = dsArr.addObject();
            n.put("name", d.name());
            n.put("source", d.source());
            if (d.description() != null) {
                n.put("description", d.description());
            }
            ArrayNode pk = n.putArray("primaryKey");
            d.primaryKey().forEach(pk::add);
            ArrayNode fields = n.putArray("fields");
            for (var f : d.fields()) {
                ObjectNode fn = fields.addObject();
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
            }
            ArrayNode dm = n.putArray("metrics");
            for (var m : d.metrics()) {
                dm.add(metricNode(m));
            }
        }
        ArrayNode mArr = out.putArray("metrics");
        for (var m : view.metrics()) {
            mArr.add(metricNode(m));
        }
        ArrayNode rArr = out.putArray("relationships");
        for (var r : view.relationships()) {
            ObjectNode n = rArr.addObject();
            n.put("name", r.name());
            n.put("from", r.from());
            n.put("to", r.to());
            ArrayNode fc = n.putArray("fromColumns");
            r.fromColumns().forEach(fc::add);
            ArrayNode tc = n.putArray("toColumns");
            r.toColumns().forEach(tc::add);
            if (r.cardinality() != null) {
                n.put("cardinality", r.cardinality());
            }
            if (r.hierarchy() != null) {
                n.put("hierarchy", r.hierarchy());
            }
            if (r.closureTable() != null) {
                n.put("closureTable", r.closureTable());
            }
        }
        return out;
    }

    private ObjectNode metricNode(com.cairn.spec.ossie.ModelDocumentTree.MetricView m) {
        ObjectNode n = JSON.createObjectNode();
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

    /** 从 POST body 解析 ModelView。缺字段按空处理，重名等由 replace 里的校验报。 */
    private com.cairn.spec.ossie.ModelDocumentTree.ModelView parseModelView(JsonNode body) {
        List<com.cairn.spec.ossie.ModelDocumentTree.DatasetView> datasets = new ArrayList<>();
        if (body.get("datasets") instanceof ArrayNode arr) {
            for (JsonNode d : arr) {
                List<com.cairn.spec.ossie.ModelDocumentTree.FieldView> fields = new ArrayList<>();
                if (d.get("fields") instanceof ArrayNode fs) {
                    for (JsonNode f : fs) {
                        fields.add(new com.cairn.spec.ossie.ModelDocumentTree.FieldView(
                                textOr(f, "name", null),
                                textOr(f, "sql", null),
                                textOr(f, "datatype", null),
                                f.path("isTime").asBoolean(false),
                                textOr(f, "description", null),
                                textOr(f, "concept", null)));
                    }
                }
                datasets.add(new com.cairn.spec.ossie.ModelDocumentTree.DatasetView(
                        textOr(d, "name", null),
                        textOr(d, "source", null),
                        strList(d.get("primaryKey")),
                        textOr(d, "description", null),
                        fields,
                        // 表单不编辑 dataset-scoped 指标：传空 → replace 会保留原有
                        List.of()));
            }
        }
        List<com.cairn.spec.ossie.ModelDocumentTree.RelationshipView> rels = new ArrayList<>();
        if (body.get("relationships") instanceof ArrayNode arr) {
            for (JsonNode r : arr) {
                rels.add(new com.cairn.spec.ossie.ModelDocumentTree.RelationshipView(
                        textOr(r, "name", null),
                        textOr(r, "from", null),
                        textOr(r, "to", null),
                        strList(r.get("fromColumns")),
                        strList(r.get("toColumns")),
                        textOr(r, "cardinality", null),
                        textOr(r, "hierarchy", null),
                        textOr(r, "closureTable", null)));
            }
        }
        // 顶层指标：表单这一版不编辑，传空 → replace 保留原有（见 replace 的注释）
        return new com.cairn.spec.ossie.ModelDocumentTree.ModelView(
                textOr(body, "name", null),
                textOr(body, "description", null),
                datasets, List.of(), rels);
    }

    private static List<String> strList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr instanceof ArrayNode a) {
            for (JsonNode n : a) {
                if (n.isTextual() && !n.asText().isBlank()) {
                    out.add(n.asText());
                }
            }
        }
        return out;
    }

    /** 收集表单不支持的顶层与 dataset 级字段。 */
    private static void collectUnsupportedModelKeys(JsonNode tree, ArrayNode out) {
        java.util.Set<String> known = java.util.Set.of(
                "version", "name", "description", "datasets", "metrics", "relationships");
        tree.fieldNames().forEachRemaining(f -> {
            if (!known.contains(f)) {
                out.add("(顶层) " + f);
            }
        });
        JsonNode dsArr = tree.get("datasets");
        if (dsArr != null && dsArr.isArray()) {
            java.util.Set<String> knownDs = java.util.Set.of(
                    "name", "source", "primary_key", "description", "fields", "metrics");
            java.util.Set<String> extra = new java.util.LinkedHashSet<>();
            for (JsonNode d : dsArr) {
                d.fieldNames().forEachRemaining(f -> {
                    if (!knownDs.contains(f)) {
                        extra.add("datasets[].dataset." + f);
                    }
                });
            }
            extra.forEach(out::add);
        }
    }

    private void editConcepts(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        if (!"POST".equals(req.method())) {
            respond(res, 405, error("method", "只支持 POST", java.util.Map.of()));
            return;
        }
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.of()));
            return;
        }
        if (v.status() != ModelVersion.Status.DRAFT) {
            respond(res, 409, error("invalid_state",
                    "只有草稿能改概念归属。这个版本是 " + v.status(), java.util.Map.of()));
            return;
        }

        JsonNode body = readBody(req);
        JsonNode arr = body.get("changes");
        if (arr == null || !arr.isArray() || arr.isEmpty()) {
            respond(res, 400, error("bad_request", "changes 不能为空", java.util.Map.of()));
            return;
        }

        List<ConceptEditor.Change> changes = new ArrayList<>();
        for (JsonNode n : arr) {
            changes.add(new ConceptEditor.Change(
                    text(n, "dataset"),
                    text(n, "field"),
                    n.hasNonNull("concept") ? n.get("concept").asText() : null));
        }

        String updated;
        try {
            updated = ConceptEditor.apply(v.doc(), changes);
        } catch (IllegalArgumentException e) {
            respond(res, 400, error("bad_request", e.getMessage(), java.util.Map.of()));
            return;
        }

        /*
         * **改完必须重新校验** —— 一次缩进算错就产出「看起来正常但解析不了」
         * 的文档，而那要到用户下次打开才发现。
         *
         * 校验失败就整单放弃，不返回半成品。
         */
        try {
            ModelStore.validate(updated);
        } catch (IllegalArgumentException e) {
            log.error("概念编辑产出了不可解析的文档 version={}", id, e);
            respond(res, 500, error("internal",
                    "编辑后的文档无法解析，已放弃本次改动。这是个 bug，请报告。",
                    java.util.Map.of()));
            return;
        }

        ObjectNode out = JSON.createObjectNode();
        out.put("doc", updated);
        out.put("rev", v.rev());
        out.put("note", "已生成新文档，尚未保存 —— 请检查后点保存");
        respond(res, 200, out);
    }

    /**
     * 所有**已发布**模型，模型名 → 解析后的模型。
     *
     * <p>解析失败的（库里的文档被手改坏了）跳过并告警 —— 它不该让
     * 整个概念页或影响面分析失败。草稿不包含：它还没生效。
     */
    private java.util.Map<String, SemanticModel> publishedModels() throws SQLException {
        java.util.Map<String, SemanticModel> out = new java.util.LinkedHashMap<>();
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

    /** 默认方言（{@code /api/v1/meta} 用）。 */
    public String defaultDialect() {
        return defaultDialect;
    }

    /**
     * 概念列表 —— 编辑器做下拉与层级展示用。
     *
     * <p>没配本体时返回空数组而非错误：**那是合法状态**，
     * 只是概念归属功能用不了。
     *
     * <p>逻辑从老的 {@code listConcepts(AdminRequest, AdminResponse)} 搬来，
     * 现在由 {@code MetaController}（{@code GET /api/v1/concepts}）与老路径
     * {@code GET /admin/concepts} 共用。
     */
    public ConceptListResponse conceptList() throws SQLException {
        // 引用计数：把当前**所有已发布模型**里声明了各概念的字段扫一遍。
        //
        // 为什么不在发布时存一张引用表：那样要维护一致性（模型回滚、
        // 本体回滚、并发发布），而这里是一次全表扫描能算出来的事。
        // 模型数量是个位数到几十个，发布版本各一份，成本可接受。
        //
        // 用「已发布」而不是「全部版本」：草稿里的归属还没生效，
        // 把它算进引用数会让用户以为删概念会破坏已经在用的东西。
        var published = publishedModels();
        var counts = new java.util.LinkedHashMap<String, Integer>();
        var refsByConcept = new java.util.LinkedHashMap<String,
                java.util.List<com.cairn.spec.ossie.ConceptReferences.Reference>>();
        var dangling = new java.util.ArrayList<DanglingRef>();
        for (var entry : published.entrySet()) {
            var byConcept = com.cairn.spec.ossie.ConceptReferences.byConcept(entry.getValue());
            for (var e : byConcept.entrySet()) {
                counts.merge(e.getKey(), e.getValue().size(), Integer::sum);
                refsByConcept.computeIfAbsent(e.getKey(), k -> new java.util.ArrayList<>())
                        .addAll(e.getValue());
            }
            if (conceptCheckEnabled) {
                for (var r : com.cairn.spec.ossie.ConceptReferences
                        .dangling(entry.getValue(), activeOntology.concepts())) {
                    dangling.add(new DanglingRef(entry.getKey(),
                            r.dataset(), r.field(), r.concept()));
                }
            }
        }

        java.util.List<ConceptView> views = new java.util.ArrayList<>();
        for (var c : activeOntology.conceptInfos()) {
            // 引用计数：有多少个已发布模型字段声明了「属于这个概念」
            var refs = refsByConcept.getOrDefault(c.concept(), java.util.List.of())
                    .stream()
                    .map(com.cairn.spec.ossie.ConceptReferences.Reference::name)
                    .toList();
            views.add(new ConceptView(
                    c.concept(),
                    c.type(),
                    java.util.List.copyOf(c.parents()),
                    java.util.List.copyOf(c.children()),
                    java.util.List.copyOf(c.requires()),
                    counts.getOrDefault(c.concept(), 0),
                    refs));
        }
        // 悬空引用：已发布模型里、指向本体中**不存在**的概念的字段。
        // 正常应当是空；非空说明有模型发布时本体里还有这个概念，之后被删了。
        //
        // 给的是**逐字段明细**而不是数量：只知道「有 2 个坏了」没法修，
        // 得知道是哪两个、挂的是哪个概念。
        return new ConceptListResponse(
                activeOntology.name(),
                activeOntology.concepts().isEmpty(),
                views,
                dangling.size(),
                dangling);
    }

    /** 取新控制器。老路径的双通道调用它，保证新老两条路径共用一份实现。 */
    private com.cairn.runtime.web.controller.MetaController metaController() {
        return context.getBean(com.cairn.runtime.web.controller.MetaController.class);
    }

    /**
     * 发布影响面：用最近的历史查询回放这个版本。见 ADR-0011。
     *
     * <p>只编译不执行 —— 影响面关心「能不能查」，不是「查出什么」。
     */
    private void impact(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.of()));
            return;
        }

        ObjectNode out = JSON.createObjectNode();

        if (auditConn == null) {
            // **明确说「不可用」，不说「无影响」** ——
            // 后者会让发布者以为检查过了。
            //
            // 提示面向**发布者**，他不一定能碰服务器。所以给「找谁 / 做什么」，
            // 不给环境变量名 —— 那是运维的事，写在业务对话框里只会让人困惑。
            out.put("available", false);
            out.put("reason", "服务端没有接审计库，看不了历史查询。"
                    + "请联系运维开启审计后重试，或按「首次发布」处理这套模型。");
            respond(res, 200, out);
            return;
        }

        int days = 7;
        int limit = 200;
        var uri = req.query();
        if (uri != null) {
            for (String kv : uri.split("&")) {
                String[] p = kv.split("=", 2);
                if (p.length == 2) {
                    try {
                        if (p[0].equals("days")) days = Integer.parseInt(p[1]);
                        if (p[0].equals("limit")) limit = Integer.parseInt(p[1]);
                    } catch (NumberFormatException ignored) {
                        // 参数不合法时用默认值，不让整个请求失败
                    }
                }
            }
        }

        try {
            var samples = new com.cairn.runtime.config.AuditSamples(auditConn)
                    .recent(days, limit);

            if (samples.isEmpty()) {
                out.put("available", true);
                out.put("days", days);
                out.put("samples", 0);
                out.put("reason", "最近 " + days + " 天没有可回放的历史查询");
                respond(res, 200, out);
                return;
            }

            var newModel = ModelStore.validate(v.doc());
            // 当前生效版本作为对照。没有发布过时用 null ——
            // 那说明这是首次发布，没有「旧行为」可比
            SemanticModel oldModel = store.published(v.modelId())
                    .map(pub -> ModelStore.validate(pub.doc()))
                    .orElse(null);

            var report = com.cairn.runtime.config.ImpactAnalysis.analyze(
                    oldModel, newModel, samples,
                    com.cairn.spec.emit.SqlDialect.of(defaultDialect));

            out.put("available", true);
            out.put("days", days);
            // samples 是**回放的查询次数**（按形状聚合后的加权和），
            // 不是形状数 —— 前端显示「共回放 N 条」，用户理解的是查询数
            out.put("samples", report.samples());
            out.put("shapes", samples.size());
            out.put("skipped", report.skipped());
            out.put("unchanged", report.unchanged());
            out.put("regressionQueries", report.regressionQueries());
            out.put("fixQueries", report.fixQueries());
            out.put("stale", oldModel == null);

            ArrayNode reg = out.putArray("regressions");
            for (var c : report.regressions()) {
                ObjectNode o = reg.addObject();
                o.put("shape", c.shape());
                o.put("count", c.count());
                o.put("reason", c.reason());
                o.put("detail", c.detail());
            }
            ArrayNode fix = out.putArray("fixes");
            for (var c : report.fixes()) {
                ObjectNode o = fix.addObject();
                o.put("shape", c.shape());
                o.put("count", c.count());
            }
        } catch (IllegalArgumentException e) {
            out.put("available", false);
            out.put("reason", "模型无法加载：" + e.getMessage());
        } catch (SQLException e) {
            out.put("available", false);
            out.put("reason", "读取审计失败：" + e.getMessage());
        }
        respond(res, 200, out);
    }

    // ────────────────────────────────────────────────────────
    // 体检与预览
    // ────────────────────────────────────────────────────────

    private void lint(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.<String, Object>of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        try {
            var model = ModelStore.validate(v.doc());
            // 带本体做体检：能查出「字段挂在叶子概念上」与「概念在本体里不存在」
            // 两类问题。两个参数都要传 —— 闭包能判「有没有子类型」，
            // 概念清单能判「存不存在」，缺一个都会漏掉一类。
            //
            // 但概念检查是否启用由 conceptCheckEnabled 决定，不传「空概念集」
            // 来兼表「没有本体」—— 那会让空本体被当成没有本体，与发布校验
            // 的结论相反。见 conceptCheckEnabled 的注释。
            var findings = conceptCheckEnabled
                    ? ModelLint.check(model, activeOntology, activeOntology.concepts())
                    : ModelLint.check(model);
            out.put("ok", findings.isEmpty());
            ArrayNode arr = out.putArray("findings");
            for (var f : findings) {
                ObjectNode o = arr.addObject();
                o.put("relationship", f.relationship());
                o.put("problem", f.problem());
                if (f.suggested() != null) {
                    o.put("suggested", f.suggested());
                }
            }
        } catch (IllegalArgumentException e) {
            out.put("ok", false);
            out.put("loadError", e.getMessage());
        }
        respond(res, 200, out);
    }

    /**
     * 预览：编译成 SQL，**不执行**。
     *
     * <p>见 ADR-0010：草稿不能出数据。这里只返回 SQL，让用户验证配置对不对。
     */
    private void preview(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.<String, Object>of()));
            return;
        }
        JsonNode body = readBody(req);
        List<String> metrics = strings(body.get("metrics"));
        List<String> groupBy = strings(body.get("groupBy"));
        String dialect = textOr(body, "dialect", defaultDialect);

        ObjectNode out = JSON.createObjectNode();
        try {
            var model = ModelStore.validate(v.doc());
            var query = new com.cairn.spec.ir.MetricQuery(metrics, groupBy, List.of(),
                    com.cairn.spec.ir.TimeGrain.DAY, null);
            var result = com.cairn.spec.Cairn.compile(model, query,
                    com.cairn.spec.emit.SqlDialect.of(dialect),
                    com.cairn.spec.auth.Policies.open(),
                    com.cairn.spec.auth.Principal.anonymous());

            if (result instanceof com.cairn.spec.plan.CompileResult.Compiled c) {
                out.put("status", "compiled");
                out.put("sql", c.sql());
                // **不返回 params 与数据** —— 草稿预览只看 SQL
            } else {
                var r = (com.cairn.spec.plan.CompileResult.Rejected) result;
                out.put("status", "rejected");
                out.put("reason", r.primaryReason().name());
                ArrayNode diags = out.putArray("diagnostics");
                for (var d : r.diagnostics()) {
                    diags.add(d.message());
                }
            }
        } catch (IllegalArgumentException e) {
            out.put("status", "invalid");
            out.put("message", e.getMessage());
        }
        out.put("draft", true);
        out.put("note", "草稿预览：只有 SQL，不执行、不返回数据（ADR-0010）");
        respond(res, 200, out);
    }

    /**
     * 血缘：这个模型里每个指标读了什么，每个字段被谁读。
     *
     * <h2>一次返回全图，而不是按指标查</h2>
     *
     * <p>界面上要能「点一个指标看它的来源，点一个字段看谁用它」。
     * 如果两边各发一次请求，用户点来点去就是 N 次往返；
     * 而一个模型的指标与字段数是几十到几百，整份算出来的 JSON 也只有几十 KB。
     *
     * <p>{@code ?metric=X} 与 {@code ?field=Y} 仍然支持 —— MCP 侧
     * 走的是单点查询，两边共用这套实现。
     *
     * <h2>为什么不复用 MCP 的 CairnTools</h2>
     *
     * <p>{@code CairnTools} 的输出是给 agent 读的（小写驼峰、带下一步建议、
     * 把「谁能修」翻成人话）。这里要的是**给界面渲染的完整数据**，
     * 形状不一样。共用底层 {@link com.cairn.spec.tool.Lineage}，
     * 而不是共用序列化 —— 层的边界在这里。
     */
    private void lineage(AdminRequest req, AdminResponse res, long id) throws IOException, SQLException {
        var v = store.byId(id).orElse(null);
        if (v == null) {
            respond(res, 404, error("not_found", "版本不存在", java.util.Map.of()));
            return;
        }
        if (!"GET".equals(req.method())) {
            respond(res, 405, error("method", "只支持 GET", java.util.Map.of()));
            return;
        }

        com.cairn.spec.model.SemanticModel model;
        try {
            model = ModelStore.validate(v.doc());
        } catch (IllegalArgumentException e) {
            respond(res, 400, error("bad_doc",
                    "这份文档解析不了，算不出血缘：" + e.getMessage(), java.util.Map.of()));
            return;
        }

        var query = queryParams(req);
        String oneMetric = query.getOrDefault("metric", null);
        String oneField = query.getOrDefault("field", null);

        ObjectNode out = JSON.createObjectNode();
        out.put("model", model.name());
        out.put("versionStatus", v.status().name());

        // 单指标：只回这一个的血缘。指标不存在时报错 ——
        // 回空对象会让界面显示「这个指标不读任何东西」，那是假话
        if (oneMetric != null && !oneMetric.isBlank()) {
            com.cairn.spec.tool.Lineage.Trace t;
            try {
                t = com.cairn.spec.tool.Lineage.lineageOf(model, oneMetric);
            } catch (IllegalArgumentException e) {
                respond(res, 404, error("unknown_metric", e.getMessage(),
                        java.util.Map.of("available", model.metrics().keySet())));
                return;
            }
            out.set("trace", traceJson(t));
            respond(res, 200, out);
            return;
        }

        // 单字段：反向影响
        if (oneField != null && !oneField.isBlank()) {
            out.set("impact", impactJson(
                    com.cairn.spec.tool.Lineage.impactOfField(model, oneField)));
            respond(res, 200, out);
            return;
        }

        // 全图
        ArrayNode metrics = out.putArray("metrics");
        for (var m : model.metrics().values()) {
            ObjectNode n = metrics.addObject();
            n.put("name", m.name());
            n.put("owner", m.owner());
            n.put("expression", m.expression());
            n.put("datatype", m.datatype().name());
            if (m.description() != null) {
                n.put("description", m.description());
            }
            // 每个指标读的列 —— 界面上展开指标就能直接看到，不用再查
            try {
                n.set("trace", traceJson(
                        com.cairn.spec.tool.Lineage.lineageOf(model, m.name())));
            } catch (IllegalArgumentException e) {
                // 理论上不会发生（m 就来自 model.metrics()）。
                // 真发生也不该让整个页面失败 —— 少一个指标的详情而已。
                log.warn("指标「{}」血缘算不出来：{}", m.name(), e.getMessage());
            }
        }

        ArrayNode datasets = out.putArray("datasets");
        for (var ds : model.datasets().values()) {
            ObjectNode n = datasets.addObject();
            n.put("name", ds.name());
            n.put("source", ds.source());
            ArrayNode cols = n.putArray("columns");
            for (var f : ds.fields()) {
                ObjectNode c = cols.addObject();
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
                // 每个字段的依赖 —— 界面点字段就展开，不用再请求
                c.set("impact", impactJson(
                        com.cairn.spec.tool.Lineage.impactOfField(model, ds.name() + "." + f.name())));
            }
        }

        // 四层图（物理表 → dataset → 字段 → 指标）。画图用
        var g = com.cairn.spec.tool.Lineage.graph(model);
        ObjectNode graph = out.putObject("graph");
        ArrayNode nodes = graph.putArray("nodes");
        for (var n : g.nodes()) {
            ObjectNode x = nodes.addObject();
            x.put("id", n.id());
            x.put("layer", n.layer().name());
            x.put("label", n.label());
        }
        ArrayNode edges = graph.putArray("edges");
        for (var e : g.edges()) {
            ObjectNode x = edges.addObject();
            x.put("from", e.from());
            x.put("to", e.to());
            x.put("kind", e.kind().name());
        }

        // 这个模型跟**别的已发布模型**有哪些牵连。
        //
        // 单模型血缘说的是「模型内部」；这一块把它接到模型外部 ——
        // 用户在这一页就能看到「这个模型的 dw.orders 还被 finance 读」，
        // 不用再跳到跨模型页去对照。
        //
        // 只在已发布版本上算：草稿还没生效，把它的跨模型关系显示出来
        // 会让人以为改草稿会波及别的模型。
        if (v.status() == ModelVersion.Status.PUBLISHED) {
            try {
                var all = publishedModels();
                var report = com.cairn.spec.tool.CrossModelLineage.analyze(all);
                ArrayNode outside = out.putArray("externalLinks");
                for (var l : report.links()) {
                    // 只留这个模型参与的那一端，另一端换成「别的模型名」
                    if (l.aModel().equals(model.name())) {
                        addExternal(outside, l, l.aModel(), l.aRefs(), l.bModel(), l.bRefs());
                    } else if (l.bModel().equals(model.name())) {
                        addExternal(outside, l, l.bModel(), l.bRefs(), l.aModel(), l.aRefs());
                    }
                }
            } catch (SQLException e) {
                // 跨模型部分算不出来不该让整页失败 —— 单模型血缘已经算好了。
                // 明说缺了它，而不是悄悄少一块。
                out.put("externalLinksError",
                        "跨模型血缘暂时算不出来：" + e.getMessage());
            }
        }

        respond(res, 200, out);
    }

    private void addExternal(ArrayNode arr, com.cairn.spec.tool.CrossModelLineage.Link l,
                             String self, java.util.List<String> selfRefs,
                             String other, java.util.List<String> otherRefs) {
        ObjectNode n = arr.addObject();
        n.put("kind", l.kind().name());
        n.put("key", l.key());
        n.put("otherModel", other);
        ArrayNode mine = n.putArray("myRefs");
        selfRefs.forEach(mine::add);
        ArrayNode theirs = n.putArray("otherRefs");
        otherRefs.forEach(theirs::add);
        n.put("weak", l.weak());
    }

    private ObjectNode traceJson(com.cairn.spec.tool.Lineage.Trace t) {
        ObjectNode o = JSON.createObjectNode();
        o.put("metric", t.metric());
        ArrayNode ds = o.putArray("datasets");
        t.datasets().forEach(ds::add);
        ArrayNode fields = o.putArray("fields");
        t.fields().forEach(fields::add);
        ArrayNode physical = o.putArray("physical");
        t.physical().forEach(physical::add);
        ArrayNode cols = o.putArray("columns");
        for (var c : t.columns()) {
            ObjectNode x = cols.addObject();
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
        }
        return o;
    }

    private ObjectNode impactJson(com.cairn.spec.tool.Lineage.FieldImpact i) {
        ObjectNode o = JSON.createObjectNode();
        o.put("field", i.field());
        ArrayNode metrics = o.putArray("metrics");
        i.metrics().forEach(metrics::add);
        ArrayNode rels = o.putArray("relationships");
        i.relationships().forEach(rels::add);
        // 界面要区分「真没人用」与「只被 join 用」—— 后者改坏了会让
        // join 静默少行，不是「没影响」
        o.put("noImpact", i.noImpact());
        return o;
    }

    /**
     * 跨模型血缘：已发布模型之间靠什么连起来。
     *
     * <h2>为什么不需要版本 id</h2>
     *
     * <p>单模型血缘问「这个版本的指标读了什么」—— 那是版本级的。
     * 跨模型血缘问「现在生效的这几份模型之间有什么关系」——
     * 生效的只有已发布版本，各模型至多一份。所以不需要选。
     *
     * <p>草稿不参与：它还没生效，算进来会让人以为改草稿会波及别的模型。
     */
    private void crossModelLineage(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var models = publishedModels();
        var report = com.cairn.spec.tool.CrossModelLineage.analyze(models);

        ObjectNode out = JSON.createObjectNode();
        ArrayNode ms = out.putArray("models");
        report.models().forEach(ms::add);

        ArrayNode links = out.putArray("links");
        for (var l : report.links()) {
            ObjectNode n = links.addObject();
            n.put("kind", l.kind().name());
            n.put("key", l.key());
            n.put("aModel", l.aModel());
            ArrayNode a = n.putArray("aRefs");
            l.aRefs().forEach(a::add);
            n.put("bModel", l.bModel());
            ArrayNode b = n.putArray("bRefs");
            l.bRefs().forEach(b::add);
            // 弱信号（仅同名）单独标出 —— 界面上要降低它的视觉权重，
            // 同名不代表同一列，当成强依赖会误导人做无谓的联动回归
            n.put("weak", l.weak());
        }

        var g = com.cairn.spec.tool.CrossModelLineage.graph(report);
        ObjectNode graph = out.putObject("graph");
        ArrayNode nodes = graph.putArray("nodes");
        for (var n : g.nodes()) {
            ObjectNode x = nodes.addObject();
            x.put("id", n.id());
            x.put("name", n.name());
            x.put("linkCount", n.linkCount());
        }
        ArrayNode edges = graph.putArray("edges");
        for (var e : g.edges()) {
            ObjectNode x = edges.addObject();
            x.put("from", e.from());
            x.put("to", e.to());
            x.put("weight", e.weight());
            ArrayNode kinds = x.putArray("kinds");
            e.kinds().forEach(k -> kinds.add(k.name()));
            x.put("strong", e.strong());
        }

        // 没有任何已发布模型时，明说 —— 空图看起来像「页面坏了」
        if (models.isEmpty()) {
            out.put("note", "还没有已发布的模型。发布后这里才有跨模型血缘可看。");
        } else if (models.size() == 1) {
            out.put("note", "只有一个已发布模型 —— 跨模型血缘要两个以上才有意义。");
        }

        respond(res, 200, out);
    }

    // ────────────────────────────────────────────────────────
    // 试查
    // ────────────────────────────────────────────────────────

    /**
     * 用指定身份试查一次。
     *
     * <h2>为什么要有它</h2>
     *
     * <p>配模型时最常问的两个问题是「这个查询能跑吗」与「销售能不能跑这个」。
     * 此前只能写 curl 打 {@code /query}，还得自己拼 {@code X-Cairn-*} 头 ——
     * 而配模型的人往往不是会写 curl 的人。
     *
     * <h2>为什么转发而不是自己编译</h2>
     *
     * <p>试查必须走真实链路。自己编译一遍会得到「试查通过、实际查询失败」
     * 这种最坏的反馈 —— 用户以为配好了，业务方一查就报错。
     *
     * <p>转发还带来一个好处：这次查询**进了审计**。试查产生的记录与
     * 真实查询无法区分，这对合规是必要的 —— 试查读的是真数据。
     *
     * <h2>为什么把身份写在请求体里</h2>
     *
     * <p>配置台的调用方是运维，他要试的是「销售看到的会是什么」。
     * 所以身份是**参数**，不是他自己的身份。转发时再把它变成
     * {@code X-Cairn-*} 头。
     */
    private void tryQuery(AdminRequest req, AdminResponse res) throws IOException {
        if (queryBase == null) {
            ObjectNode out = JSON.createObjectNode();
            out.put("status", "unavailable");
            out.put("message", "配置台没有连上查询服务，试查不可用。"
                    + "（{@code cairn serve --store} 会同时起两者）");
            respond(res, 200, out);
            return;
        }

        JsonNode body = readBody(req);
        String user = textOr(body, "user", "anonymous");
        JsonNode query = body.get("query");
        if (query == null || !query.isObject()) {
            respond(res, 400, error("bad_request",
                    "缺 query（要试查的那次查询）", java.util.Map.of()));
            return;
        }

        var forwardReq = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(queryBase + "/query"))
                .header("Content-Type", "application/json")
                .header("X-Cairn-User", user);

        // 角色与属性照抄成头。属性值可能是中文，按 /query 的约定 URL 编码。
        var roles = strings(body.get("roles"));
        if (!roles.isEmpty()) {
            forwardReq.header("X-Cairn-Roles", String.join(",", roles));
        }
        JsonNode attrs = body.get("attrs");
        if (attrs != null && attrs.isObject()) {
            attrs.fields().forEachRemaining(e -> forwardReq.header(
                    "X-Cairn-Attr-" + e.getKey(),
                    java.net.URLEncoder.encode(e.getValue().asText(),
                            java.nio.charset.StandardCharsets.UTF_8)));
        }

        java.net.http.HttpResponse<String> resp;
        try {
            resp = java.net.http.HttpClient.newHttpClient().send(
                    forwardReq.POST(java.net.http.HttpRequest.BodyPublishers
                            .ofString(query.toString(), java.nio.charset.StandardCharsets.UTF_8))
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(
                            java.nio.charset.StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            respond(res, 502, error("unreachable", "试查被中断", java.util.Map.of()));
            return;
        } catch (Exception e) {
            respond(res, 502, error("unreachable",
                    "连不上查询服务：" + e.getMessage(), java.util.Map.of()));
            return;
        }

        // 原样转回。**不改状态码** —— 调用方要看的就是真实结果：
        // 200 执行了、422 被拒、500 执行失败。把它统一成 200 会丢掉信息。
        ObjectNode out = JSON.createObjectNode();
        out.put("httpStatus", resp.statusCode());
        JsonNode parsed;
        try {
            parsed = JSON.readTree(resp.body());
        } catch (IOException e) {
            parsed = null;
        }
        if (parsed != null) {
            out.set("result", parsed);
        } else {
            out.put("raw", resp.body());
        }
        out.put("asUser", user);
        ArrayNode rs = out.putArray("asRoles");
        roles.forEach(rs::add);
        respond(res, 200, out);
    }

    // ────────────────────────────────────────────────────────
    // 跨模型搜索
    // ────────────────────────────────────────────────────────

    /**
     * 搜已发布模型里的指标、表、字段。
     *
     * <p>**空关键字返回空**，不是返回全部 —— 那叫浏览，不叫搜索，
     * 而且几十个模型的全部条目会把页面撑爆。
     */
    private void searchCatalog(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var q = decodedQueryParams(req);
        String keyword = q.get("q");
        if (keyword == null || keyword.isBlank()) {
            ObjectNode empty = JSON.createObjectNode();
            empty.putArray("hits");
            empty.put("note", "给一个关键字。空关键字不搜索。");
            respond(res, 200, empty);
            return;
        }
        int limit = intParam(q, "limit", 100);
        var result = new com.cairn.runtime.config.CatalogSearch(store)
                .search(keyword, q.get("kind"), limit);

        ObjectNode out = JSON.createObjectNode();
        out.put("keyword", keyword.trim());
        out.put("scannedModels", result.scannedModels());
        out.put("totalModels", result.totalModels());
        if (result.scannedModels() < result.totalModels()) {
            // 有模型被跳过 —— 说明它没有已发布版本。说出来，
            // 否则用户会以为「搜不到 = 不存在」
            out.put("note", (result.totalModels() - result.scannedModels())
                    + " 个模型没有已发布版本，不参与搜索。");
        }
        ArrayNode arr = out.putArray("hits");
        for (var h : result.hits()) {
            ObjectNode n = arr.addObject();
            n.put("kind", h.kind());
            n.put("model", h.model());
            n.put("qualified", h.qualified());
            n.put("name", h.name());
            if (h.owner() != null) {
                n.put("owner", h.owner());
            }
            if (h.description() != null) {
                n.put("description", h.description());
            }
            if (h.datatype() != null) {
                n.put("datatype", h.datatype());
            }
        }
        out.put("truncated", result.hits().size() >= limit);
        respond(res, 200, out);
    }

    // ────────────────────────────────────────────────────────
    // 数据源注册
    // ────────────────────────────────────────────────────────

    /**
     * 列出数据源。
     *
     * <p>**不返回密码**，只返回它所在的环境变量名。运维需要知道的是
     * 「这个数据源的密码该 export 到哪个变量」，不是密码本身。
     */
    private void listDataSources(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        ObjectNode out = JSON.createObjectNode();
        ArrayNode arr = out.putArray("datasources");
        var registered = dataSources.list();
        for (var e : registered) {
            arr.add(dsJson(e));
        }

        // 模型实际用了哪些 source 前缀 —— 这是登记时最容易错的地方。
        //
        // 用户按直觉会填「模型名」（retail），而模型里写的是
        // source: cairn_retail.orders，前缀是 cairn_retail。
        // 两个名字对不上，查询时报 datasource_missing，
        // 而错误信息看起来像模型配错了。
        //
        // 所以这里把「已发布模型引用的前缀」与「已登记的名字」比一遍，
        // 差集就是**必须补登记**的那些。
        var used = new java.util.TreeSet<String>();
        for (var m : store.listModels()) {
            var pub = store.published(m.id()).orElse(null);
            if (pub == null) {
                continue;
            }
            com.cairn.spec.model.SemanticModel model;
            try {
                model = ModelStore.validate(pub.doc());
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (var d : model.datasets().values()) {
                used.add(com.cairn.exec.DataSourceConfig.datasourceOf(d.source()));
            }
        }
        var names = new java.util.TreeSet<String>();
        for (var e : registered) {
            names.add(e.name());
        }
        ArrayNode refs = out.putArray("referenced");
        for (String u : used) {
            ObjectNode n = refs.addObject();
            n.put("prefix", u);
            n.put("registered", names.contains(u));
        }
        // 通配 "*" 兜底时，未登记的前缀也能查 —— 那说明用的是环境变量
        out.put("wildcardFallback", names.contains("*"));

        respond(res, 200, out);
    }

    private void createDataSource(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String name = text(body, "name");
        String url = text(body, "jdbcUrl");
        String dialect = textOr(body, "dialect", "mysql");
        String user = textOr(body, "username", "");
        String desc = textOr(body, "description", "");
        String by = textOr(body, "by", "console");

        try {
            long id = dataSources.create(name, url, user, dialect, desc, by);
            ObjectNode out = JSON.createObjectNode();
            out.put("id", id);
            out.put("name", name);
            out.put("passwordEnv", DataSourceStore.passwordEnvName(name));
            // 密码是否已设置 —— 没设置的话用户现在就该去 export 它，
            // 而不是等到查询失败才发现
            out.put("passwordPresent", System.getenv(
                    DataSourceStore.passwordEnvName(name)) != null);
            respond(res, 201, out);
        } catch (IllegalArgumentException e) {
            respond(res, 400, error("bad_request", e.getMessage(), java.util.Map.of()));
        }
    }

    private void updateDataSource(AdminRequest req, AdminResponse res, String name) throws IOException, SQLException {
        var existing = dataSources.byName(name);
        if (existing == null) {
            respond(res, 404, error("not_found", "数据源不存在：" + name, java.util.Map.of()));
            return;
        }
        JsonNode body = readBody(req);
        String newName = textOr(body, "name", existing.name());
        String url = textOr(body, "jdbcUrl", existing.jdbcUrl());
        String dialect = textOr(body, "dialect", existing.dialect());
        String user = textOr(body, "username", existing.username());
        String desc = textOr(body, "description", existing.description());
        int rev = body.hasNonNull("rev") ? body.get("rev").asInt() : existing.rev();
        String by = textOr(body, "by", "console");

        try {
            int next = dataSources.update(existing.id(), newName, url, user, dialect,
                    desc, rev, by);
            ObjectNode out = JSON.createObjectNode();
            out.put("rev", next);
            out.put("name", newName);
            out.put("passwordEnv", DataSourceStore.passwordEnvName(newName));
            if (!newName.equals(existing.name())) {
                // 改名字会让密码环境变量也变。必须说出来，否则用户
                // 会以为「只是改了个显示名」，然后查询全部失败。
                out.put("note", "名字改了，密码环境变量也跟着变成 "
                        + DataSourceStore.passwordEnvName(newName)
                        + "。记得同步导出。");
            }
            respond(res, 200, out);
        } catch (IllegalArgumentException e) {
            respond(res, 400, error("bad_request", e.getMessage(), java.util.Map.of()));
        }
    }

    private void deleteDataSource(AdminRequest req, AdminResponse res, String name) throws IOException, SQLException {
        var existing = dataSources.byName(name);
        if (existing == null) {
            respond(res, 404, error("not_found", "数据源不存在：" + name, java.util.Map.of()));
            return;
        }
        dataSources.delete(name);
        respond(res, 200, JSON.createObjectNode().put("status", "deleted").put("name", name));
    }

    /**
     * 试连。
     *
     * <p>**真去连一次**，不走连接池 —— 池里可能有一条早就断了但还没被
     * 淘汰的连接，它会让测试通过而实际查询失败。
     */
    private void testDataSource(AdminRequest req, AdminResponse res, String name) throws IOException, SQLException {
        var existing = dataSources.byName(name);
        if (existing == null) {
            respond(res, 404, error("not_found", "数据源不存在：" + name, java.util.Map.of()));
            return;
        }
        var r = dataSources.test(existing);
        ObjectNode out = JSON.createObjectNode();
        out.put("ok", r.ok());
        out.put("elapsedMs", r.elapsedMs());
        if (r.product() != null) {
            out.put("product", r.product());
        }
        out.put("message", r.message());
        out.put("passwordEnv", existing.passwordEnv());
        respond(res, 200, out);
    }

    private static ObjectNode dsJson(DataSourceStore.Entry e) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", e.id());
        n.put("name", e.name());
        n.put("jdbcUrl", e.jdbcUrl());
        n.put("username", e.username());
        n.put("dialect", e.dialect());
        n.put("passwordEnv", e.passwordEnv());
        n.put("description", e.description());
        n.put("rev", e.rev());
        n.put("updatedBy", e.updatedBy());
        // 密码在不在 —— 界面据此显示「已配置 / 未配置」
        n.put("passwordPresent", System.getenv(e.passwordEnv()) != null);
        return n;
    }

    // ────────────────────────────────────────────────────────
    // 治理：健康度、责任人、评论
    // ────────────────────────────────────────────────────────

    /**
     * 全部已发布模型的健康度。
     *
     * <p>只看**已发布**的：草稿对查询端不存在，它的健康度不构成任何风险。
     * 把草稿算进来会让人以为生产出了问题 —— 而真正该看的是「现在跑着的这份
     * 模型健康吗」。
     *
     * <p>响应里同时带上「孤儿责任人」与「复核到期」，因为它们都是
     * 「模型状态 + 治理元数据」合起来才有的结论，分两次请求会让界面
     * 要自己拼，而拼错时没有第二处能发现。
     */
    private void healthAll(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var published = publishedModels();
        var owners = metricOwners.reconcile(published);
        java.time.Instant now = java.time.Instant.now();

        ObjectNode out = JSON.createObjectNode();
        ArrayNode models = out.putArray("models");
        int totalScore = 0;
        int usable = 0;
        int unhealthy = 0;

        // 每个模型最多算一次 lint，概念检查的结果与 /lint 端点同源
        var lintByModel = new java.util.LinkedHashMap<String,
                java.util.List<com.cairn.spec.ossie.ModelLint.Finding>>();
        for (var e : published.entrySet()) {
            lintByModel.put(e.getKey(), lintOf(e.getValue()));
        }

        for (var e : published.entrySet()) {
            String name = e.getKey();
            var h = com.cairn.spec.tool.ModelHealth.of(e.getValue(),
                    lintByModel.getOrDefault(name, java.util.List.of()));
            totalScore += h.score();
            if (h.usable()) {
                usable++;
            }
            if (!h.usable()) {
                unhealthy++;
            }

            ObjectNode m = models.addObject();
            m.put("model", name);
            healthJson(m, h);

            // 责任人覆盖率：有多少指标有人负责。
            // 这不是扣分项 —— 一个内部原型不需要责任人 ——
            // 但它是个会被人问到的数（「这些数谁管」）。
            long metricCount = e.getValue().metrics().size();
            long covered = owners.entries().stream()
                    .filter(o -> o.modelName().equals(name))
                    .filter(o -> e.getValue().metric(o.metricName()).isPresent())
                    .count();
            m.put("metricCount", metricCount);
            m.put("metricsWithOwner", covered);

            // 指标清单。治理页要用它来指派责任人 ——
            // 让前端再发 N 个请求去各版本详情里取，会让「指派」变成
            // 一个要等两轮网络的功能，而它本该是点一下就开。
            ArrayNode metrics = m.putArray("metrics");
            for (var metric : e.getValue().metrics().values()) {
                ObjectNode mo = metrics.addObject();
                mo.put("name", metric.name());
                if (metric.description() != null) {
                    mo.put("description", metric.description());
                }
            }

            long overdue = owners.entries().stream()
                    .filter(o -> o.modelName().equals(name))
                    .filter(o -> o.reviewOverdue(now))
                    .count();
            m.put("ownersOverdue", overdue);
        }

        ObjectNode summary = out.putObject("summary");
        summary.put("modelCount", published.size());
        summary.put("usable", usable);
        summary.put("unusable", unhealthy);
        summary.put("averageScore",
                published.isEmpty() ? 100 : Math.round(totalScore * 1.0 / published.size()));
        summary.put("orphanOwners", owners.orphans().size());

        ArrayNode orphans = out.putArray("orphans");
        for (var o : owners.orphans()) {
            ObjectNode n = orphans.addObject();
            n.put("model", o.modelName());
            n.put("metric", o.metricName());
            if (o.owner() != null) {
                n.put("owner", o.owner());
            }
        }
        respond(res, 200, out);
    }

    /** 把一个 {@link com.cairn.spec.tool.ModelHealth.Health} 写进 JSON。 */
    private static void healthJson(ObjectNode parent,
            com.cairn.spec.tool.ModelHealth.Health h) {
        parent.put("score", h.score());
        parent.put("usable", h.usable());
        parent.put("blocking", h.blocking());
        parent.put("quality", h.quality());

        ArrayNode checks = parent.putArray("checks");
        for (var c : h.checks()) {
            ObjectNode o = checks.addObject();
            o.put("id", c.id());
            o.put("title", c.title());
            o.put("why", c.why());
            o.put("pass", c.pass());
            o.put("weight", c.weight());
            o.put("severity", c.severity().name());
            ArrayNode d = o.putArray("detail");
            c.detail().forEach(d::add);
        }
    }

    /**
     * 跑一轮体检，写快照，返回该播报的变化。
     *
     * <p>这个端点**不负责送达**。它算出消息，由调用方决定发到哪 ——
     * cron 打它一次然后转发到 webhook，或者界面轮询拿「未读提醒」。
     * 把发送方式钉在这里会让换渠道变成一次发版。
     */
    private void healthRun(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var published = publishedModels();
        var run = healthWatch.run(published, this::lintOf);

        ObjectNode out = JSON.createObjectNode();
        out.put("takenAt", run.takenAt().toString());

        ObjectNode results = out.putObject("results");
        for (var e : run.results().entrySet()) {
            ObjectNode m = results.putObject(e.getKey());
            healthJson(m, e.getValue());
        }

        ArrayNode notes = out.putArray("notifications");
        for (var n : run.notifications()) {
            ObjectNode o = notes.addObject();
            o.put("kind", n.kind().name());
            o.put("model", n.model());
            o.put("previous", n.previous());
            o.put("current", n.current());
            o.put("message", n.message());
            ArrayNode added = o.putArray("addedFailing");
            n.addedFailing().forEach(added::add);
            ArrayNode fixed = o.putArray("fixedFailing");
            n.fixedFailing().forEach(fixed::add);
        }
        out.put("notified", run.notifications().size());
        respond(res, 200, out);
    }

    private void healthHistory(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var q = decodedQueryParams(req);
        String model = q.get("model");
        if (model == null || model.isBlank()) {
            respond(res, 400, error("bad_request", "缺少 ?model=", java.util.Map.of()));
            return;
        }
        int days;
        try {
            days = Integer.parseInt(q.getOrDefault("days", "30"));
        } catch (NumberFormatException e) {
            respond(res, 400, error("bad_request", "days 不是数字", java.util.Map.of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("model", model);
        ArrayNode points = out.putArray("points");
        for (var row : healthWatch.history(model, days)) {
            ObjectNode p = points.addObject();
            p.put("at", String.valueOf(row.get("at")));
            p.put("score", (Integer) row.get("score"));
            p.put("blocking", (Integer) row.get("blocking"));
            p.put("quality", (Integer) row.get("quality"));
        }
        respond(res, 200, out);
    }

    /**
     * 算一个模型的静态体检结果（含概念归属）。
     *
     * <p>与 /lint 端点共用一个口径。分成两处实现的话，健康度报的问题
     * 会和体检页列的对不上 —— 用户会开始怀疑两个数都不对。
     */
    private java.util.List<com.cairn.spec.ossie.ModelLint.Finding> lintOf(
            SemanticModel model) {
        return conceptCheckEnabled
                ? com.cairn.spec.ossie.ModelLint.check(
                        model, activeOntology, activeOntology.concepts())
                : com.cairn.spec.ossie.ModelLint.check(model);
    }

    /**
     * 指标责任人列表。
     *
     * <p>默认与已发布模型对账（{@code reconcile=true}），把孤儿单独返回 ——
     * 一条挂在已删指标上的责任人会让人以为那个数还有人在盯。
     */
    private void listOwners(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var q = decodedQueryParams(req);
        boolean reconcile = !"false".equalsIgnoreCase(q.getOrDefault("reconcile", "true"));

        ObjectNode out = JSON.createObjectNode();
        if (reconcile) {
            var published = publishedModels();
            var review = metricOwners.reconcile(published);
            ArrayNode arr = out.putArray("owners");
            review.entries().forEach(o -> arr.add(ownerJson(o)));
            ArrayNode orphans = out.putArray("orphans");
            review.orphans().forEach(o -> orphans.add(ownerJson(o)));
        } else {
            ArrayNode arr = out.putArray("owners");
            metricOwners.list().forEach(o -> arr.add(ownerJson(o)));
            out.putArray("orphans");
        }
        respond(res, 200, out);
    }

    private static ObjectNode ownerJson(MetricOwnerStore.Entry o) {
        ObjectNode n = JSON.createObjectNode();
        n.put("model", o.modelName());
        n.put("metric", o.metricName());
        if (o.owner() != null) {
            n.put("owner", o.owner());
        }
        if (o.backup() != null) {
            n.put("backup", o.backup());
        }
        if (o.sla() != null) {
            n.put("sla", o.sla());
        }
        if (o.reviewDays() != null) {
            n.put("reviewDays", o.reviewDays());
        }
        if (o.description() != null) {
            n.put("description", o.description());
        }
        n.put("rev", o.rev());
        if (o.updatedBy() != null) {
            n.put("updatedBy", o.updatedBy());
        }
        if (o.updatedAt() != null) {
            n.put("updatedAt", o.updatedAt().toString());
            n.put("overdue", o.reviewOverdue(java.time.Instant.now()));
        }
        return n;
    }

    /**
     * 保存一条责任人。
     *
     * <p><b>指标必须真实存在</b>（在当前已发布模型里）。允许给不存在的指标
     * 录责任人，会让「孤儿」这个信号失去意义 —— 每个拼错的指标名都会
     * 制造一条孤儿，而真正该看的那个会被淹没。
     */
    private void saveOwner(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String modelName = text(body, "model");
        String metricName = text(body, "metric");

        var published = publishedModels();
        var model = published.get(modelName);
        if (model == null) {
            respond(res, 404, error("not_found",
                    "没有已发布的模型「" + modelName + "」。责任人只能挂在生效的指标上。",
                    java.util.Map.of()));
            return;
        }
        if (model.metric(metricName).isEmpty()) {
            respond(res, 400, error("unknown_metric",
                    "模型「" + modelName + "」里没有指标「" + metricName + "」。",
                    java.util.Map.of("available",
                            new java.util.TreeSet<>(model.metrics().keySet()))));
            return;
        }

        Integer reviewDays = body.hasNonNull("reviewDays") ? body.get("reviewDays").asInt() : null;
        Integer rev = body.hasNonNull("rev") ? body.get("rev").asInt() : null;
        var saved = metricOwners.save(modelName, metricName,
                optional(body, "owner"), optional(body, "backup"),
                optional(body, "sla"), reviewDays, optional(body, "description"),
                rev, textOr(body, "by", "anonymous"));
        respond(res, 200, ownerJson(saved));
    }

    private void deleteOwner(AdminRequest req, AdminResponse res, String modelName, String metricName)
            throws IOException, SQLException {
        boolean removed = metricOwners.delete(
                java.net.URLDecoder.decode(modelName, java.nio.charset.StandardCharsets.UTF_8),
                java.net.URLDecoder.decode(metricName, java.nio.charset.StandardCharsets.UTF_8));
        if (!removed) {
            respond(res, 404, error("not_found", "没有这条责任人记录", java.util.Map.of()));
            return;
        }
        respond(res, 200, java.util.Map.of("status", "ok"));
    }

    private void listComments(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var q = decodedQueryParams(req);
        String subject = q.get("subject");
        if (subject == null || subject.isBlank()) {
            respond(res, 400, error("bad_request",
                    "缺少 ?subject=（model:<名> / metric:<模型>.<指标> / version:<id>）",
                    java.util.Map.of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("subject", subject);
        ArrayNode arr = out.putArray("comments");
        for (var c : comments.list(subject)) {
            arr.add(commentJson(c));
        }
        respond(res, 200, out);
    }

    private void addComment(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String subject = text(body, "subject");
        String text = text(body, "body");
        var saved = comments.add(subject, text, textOr(body, "author", "anonymous"));
        respond(res, 201, commentJson(saved));
    }

    private void commentsForModel(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var q = decodedQueryParams(req);
        String model = q.get("model");
        if (model == null || model.isBlank()) {
            respond(res, 400, error("bad_request", "缺少 ?model=", java.util.Map.of()));
            return;
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("model", model);
        ArrayNode arr = out.putArray("comments");
        for (var c : comments.forModel(model)) {
            arr.add(commentJson(c));
        }
        respond(res, 200, out);
    }

    private static ObjectNode commentJson(CommentStore.Comment c) {
        ObjectNode o = JSON.createObjectNode();
        o.put("id", c.id());
        o.put("subject", c.subject());
        o.put("body", c.body());
        o.put("author", c.author());
        o.put("at", c.at().toString());
        return o;
    }

    // ────────────────────────────────────────────────────────
    // 审计查询
    // ────────────────────────────────────────────────────────

    /**
     * 审计记录：谁、什么时候、查了什么、结果如何。
     *
     * <h2>为什么这里要说「没接审计库」而不是「没有记录」</h2>
     *
     * <p>两者在界面上长得一样（都是空列表），但含义完全不同：
     * 前者是「这个部署没开审计」，后者是「开了但没人查过」。
     * 把前者显示成后者，合规审计时会得出「这段时间没人查过敏感数据」
     * 这种**错误结论** —— 而那个结论是要签字的。
     */
    private void queryAudit(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        // 审计查询的关键字可能是中文（指标名、用户名），必须解码 ——
        // 不解码的话界面上搜「华东」永远搜不到
        var q = decodedQueryParams(req);
        ObjectNode out = JSON.createObjectNode();

        if (auditConn == null) {
            out.put("available", false);
            out.put("reason", "服务端没有接审计库，查不到历史记录。"
                    + "这不等于「没有人查过」—— 请联系运维开启审计。");
            respond(res, 200, out);
            return;
        }

        var aq = new com.cairn.runtime.config.AuditQuery(auditConn);
        if (!aq.available()) {
            out.put("available", false);
            out.put("reason", "审计库已连接，但 cairn_audit 表不存在。"
                    + "服务可能刚部署，还没有产生过查询记录。");
            respond(res, 200, out);
            return;
        }

        var filter = new com.cairn.runtime.config.AuditQuery.Filter(
                intParam(q, "days", 7),
                q.get("user"),
                q.get("outcome"),
                q.get("q"),
                intParam(q, "page", 1),
                intParam(q, "size", 50));

        var page = aq.query(filter);

        out.put("available", true);
        out.put("days", filter.days());
        out.put("page", page.page());
        out.put("size", page.size());
        out.put("total", page.total());

        ArrayNode arr = out.putArray("entries");
        for (var e : page.entries()) {
            ObjectNode n = arr.addObject();
            n.put("traceId", e.traceId());
            if (e.at() != null) {
                n.put("at", e.at().toString());
            }
            n.put("userId", e.userId());
            ArrayNode roles = n.putArray("roles");
            e.roles().forEach(roles::add);
            n.put("outcome", e.outcome());
            if (e.reason() != null) {
                n.put("reason", e.reason());
            }
            ArrayNode ms = n.putArray("metrics");
            e.metrics().forEach(ms::add);
            ArrayNode gb = n.putArray("groupBy");
            e.groupBy().forEach(gb::add);
            ArrayNode ff = n.putArray("filterFields");
            e.filterFields().forEach(ff::add);
            if (e.grain() != null) {
                n.put("grain", e.grain());
            }
            if (e.rowCount() != null) {
                n.put("rowCount", e.rowCount());
            }
            if (e.truncated() != null) {
                n.put("truncated", e.truncated());
            }
            if (e.elapsedMs() != null) {
                n.put("elapsedMs", e.elapsedMs());
            }
            if (e.errorMsg() != null) {
                n.put("errorMsg", e.errorMsg());
            }
            if (e.sqlText() != null) {
                n.put("sql", e.sqlText());
            }
        }

        ObjectNode st = out.putObject("stats");
        ObjectNode byOutcome = st.putObject("byOutcome");
        page.stats().byOutcome().forEach(byOutcome::put);
        ArrayNode reasons = st.putArray("topReasons");
        page.stats().topReasons().forEach(c -> {
            ObjectNode o = reasons.addObject();
            o.put("key", c.key());
            o.put("count", c.count());
        });
        ArrayNode users = st.putArray("topUsers");
        page.stats().topUsers().forEach(c -> {
            ObjectNode o = users.addObject();
            o.put("key", c.key());
            o.put("count", c.count());
        });
        ArrayNode metrics = st.putArray("topMetrics");
        page.stats().topMetrics().forEach(c -> {
            ObjectNode o = metrics.addObject();
            o.put("key", c.key());
            o.put("count", c.count());
        });
        ArrayNode denied = st.putArray("topDeniedShapes");
        page.stats().topDeniedShapes().forEach(c -> {
            ObjectNode o = denied.addObject();
            o.put("key", c.key());
            o.put("count", c.count());
        });

        respond(res, 200, out);
    }

    private static int intParam(java.util.Map<String, String> q, String key, int fallback) {
        String v = q.get(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            // 参数不合法时用默认值 —— 列表页不该因为一个坏参数整个 400
            return fallback;
        }
    }

    // ────────────────────────────────────────────────────────
    // 权限策略
    // ────────────────────────────────────────────────────────

    /**
     * 读当前策略。
     *
     * <p>除了原文，还返回**解析后的规则摘要** —— 界面上要能直接展示
     * 「有几条规则、每条给谁」，而不是让用户去读 YAML。
     *
     * <p>解析失败时照样返回原文 + {@code parseError}：运维需要看到
     * 库里那份坏掉的原文才能修。只报错不返回原文等于让他去翻数据库。
     */
    private void getPolicy(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        var doc = accessPolicies.current();
        ObjectNode out = JSON.createObjectNode();
        out.put("doc", doc.doc());
        out.put("rev", doc.rev());
        if (doc.updatedBy() != null) {
            out.put("updatedBy", doc.updatedBy());
        }
        if (doc.updatedAt() != null) {
            out.put("updatedAt", doc.updatedAt().toString());
        }
        out.put("configured", !doc.isEmpty());
        out.put("enforced", policyEnforced);

        if (doc.isEmpty()) {
            out.put("note", policyEnforced
                    ? "还没有配置策略。当前全部拒绝 —— 任何查询都会返回 FORBIDDEN。"
                    : "还没有配置策略。服务以 --open 运行，查询全放行 —— "
                            + "策略存了也不会生效。");
            respond(res, 200, out);
            return;
        }
        try {
            var p = com.cairn.spec.auth.PolicyLoader.load(doc.doc(), "cairn_access_policy");
            out.set("parsed", JSON.valueToTree(p.toMap()));
            out.put("ruleCount", p.rules().size());
            // 写了但永远不会生效的规则。静默越权的来源，必须报出来。
            ArrayNode shadowed = out.putArray("shadowedRules");
            p.shadowedRules().forEach(shadowed::add);
        } catch (com.cairn.spec.auth.PolicyLoader.PolicyFormatException e) {
            // 库里的策略坏了。**不抛出** —— 界面要能显示原文供修复
            out.put("parseError", e.getMessage());
            out.put("ruleCount", 0);
        }
        respond(res, 200, out);
    }

    /**
     * 保存策略。
     *
     * <p>**先解析再存** —— 见 {@link AccessPolicyStore#save}。
     * 格式错的策略当场 400，带规则名与字段名，而不是存进去等下次启动炸。
     */
    private void savePolicy(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String doc = text(body, "doc");
        if (doc == null || doc.isBlank()) {
            respond(res, 400, error("bad_request", "缺 doc（策略文档原文）", java.util.Map.of()));
            return;
        }
        int rev = body.hasNonNull("rev") ? body.get("rev").asInt() : 0;
        String by = textOr(body, "by", "unknown");

        try {
            int next = accessPolicies.save(doc, rev, by);
            var loaded = accessPolicies.load();
            activePolicy = loaded;
            // 通知查询服务换策略 —— 不换的话运维会以为改了没生效。
            // --open 时不通知：那个模式的语义就是「全放行」，
            // 在这里偷偷换成拒绝会让本地调试莫名其妙地失败。
            if (policyEnforced) {
                policyListener.accept(loaded);
            }

            ObjectNode out = JSON.createObjectNode();
            out.put("rev", next);
            out.put("ruleCount", loaded.rules().size());
            out.put("status", "saved");
            out.put("enforced", policyEnforced);
            if (!policyEnforced) {
                out.put("note", "服务以 --open 运行，策略已保存但查询侧仍全放行。");
            }
            respond(res, 200, out);
        } catch (AccessPolicyStore.ConflictException e) {
            ObjectNode out = error("conflict", e.getMessage(), java.util.Map.of());
            out.put("expectedRev", e.expected());
            out.put("actualRev", e.actual());
            respond(res, 409, out);
        } catch (com.cairn.spec.auth.PolicyLoader.PolicyFormatException e) {
            // 格式错：400，带上解析器的详细消息（它已经指到规则名与字段）
            respond(res, 400, error("bad_policy", e.getMessage(), java.util.Map.of()));
        }
    }

    /**
     * 结构化改写策略：把界面上的规则列表变成一份新文档。
     *
     * <h2>为什么不保存</h2>
     *
     * <p>与本体/模型的表单模式（ADR-0021）一致：这次请求返回**改好的文档**，
     * 用户看到原文变化后自己点「保存并生效」。表单操作直接落库会让
     * 「点一下删除」变成一次不可撤销的版本写入。
     *
     * <h2>校验</h2>
     *
     * <p>序列化后用 {@link com.cairn.spec.auth.PolicyLoader} 解析一遍。
     * 解析不过就把解析器的原话返回（它已经指到规则名与字段），
     * 而不是把一份存不进库的文档交给用户。
     */
    private void policyStructure(AdminRequest req, AdminResponse res) throws IOException {
        JsonNode body = readBody(req);
        JsonNode parsed = body.get("parsed");
        if (parsed == null || !parsed.isObject()) {
            respond(res, 400, error("bad_request",
                    "缺 parsed（{default, rules:[...]}）", java.util.Map.of()));
            return;
        }
        // 与 PolicyLoader / RuleBasedPolicy.toMap 的形状对齐。
        // 直接用它序列化成 YAML —— 不自己拼字符串：
        // 拼字符串时一个含冒号或 # 的规则名就能把文档写坏。
        String doc;
        try {
            doc = com.cairn.spec.ossie.ModelDocumentTree.write(
                    (ObjectNode) JSON.valueToTree(parsed));
        } catch (RuntimeException e) {
            respond(res, 400, error("bad_policy", e.getMessage(), java.util.Map.of()));
            return;
        }

        // 序列化出来必须能解析 —— 不能返回一份存不进去的文档
        try {
            com.cairn.spec.auth.PolicyLoader.load(doc, "表单写回");
        } catch (com.cairn.spec.auth.PolicyLoader.PolicyFormatException e) {
            respond(res, 400, error("bad_policy", e.getMessage(), java.util.Map.of()));
            return;
        }
        respond(res, 200, java.util.Map.of("doc", doc));
    }

    /**
     * 试算：这个身份能不能查这个资源。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>策略写完，运维没法确认「华东销售到底能不能看 orders」——
     * 只能让销售真的去查一次，看报不报错。那既慢又要打扰业务方。
     *
     * <p>这个端点让运维**当场试**：填身份、填资源，看命中哪条规则、
     * 最终判定是什么。它不执行查询，只跑权限判定。
     *
     * <h2>它必须能解释「为什么」</h2>
     *
     * <p>只返回 ALLOW / DENY 没有用 —— 运维要知道是哪条规则生效了。
     * 所以返回命中规则名与行级作用域。
     */
    private void checkPolicy(AdminRequest req, AdminResponse res) throws IOException, SQLException {
        JsonNode body = readBody(req);
        String user = textOr(body, "user", "anonymous");

        java.util.Set<String> roles = new java.util.LinkedHashSet<>();
        for (String r : strings(body.get("roles"))) {
            roles.add(r);
        }
        java.util.Map<String, String> attrs = new java.util.LinkedHashMap<>();
        JsonNode attrsNode = body.get("attrs");
        if (attrsNode != null && attrsNode.isObject()) {
            attrsNode.fields().forEachRemaining(e ->
                    attrs.put(e.getKey(), e.getValue().asText()));
        }
        var who = new com.cairn.spec.auth.Principal(user, roles, attrs);

        // 三个都是可选的 —— 只填身份也能试算「这个身份有没有任何权限」。
        // 用 optional() 而不是 text()：后者缺字段就抛 400，
        // 而这里缺字段是正常的。
        String modelName = optional(body, "model");
        String metricName = optional(body, "metric");
        String datasetName = optional(body, "dataset");

        // 用**当前生效**的策略，不是库里那份 —— 若两者不一致说明
        // 保存后没通知到查询侧，那本身是个要报出来的问题
        var policy = activePolicy;
        if (!(policy instanceof com.cairn.spec.auth.RuleBasedPolicy rp)) {
            respond(res, 200, JSON.createObjectNode()
                    .put("note", "当前策略不是规则驱动型，无法试算"));
            return;
        }

        ObjectNode out = JSON.createObjectNode();
        out.put("user", user);
        out.put("enforced", policyEnforced);
        ArrayNode rs = out.putArray("roles");
        roles.forEach(rs::add);
        if (metricName != null) {
            out.put("metric", metricName);
        }
        if (datasetName != null) {
            out.put("dataset", datasetName);
        }

        // 需要模型才能算行级作用域（要知道表里有哪些字段）
        com.cairn.spec.model.SemanticModel model = null;
        if (modelName != null) {
            var summary = store.findModelByName(modelName).orElse(null);
            if (summary == null) {
                respond(res, 404, error("unknown_model", "模型不存在：" + modelName,
                        java.util.Map.of()));
                return;
            }
            var published = store.published(summary.id()).orElse(null);
            if (published == null) {
                respond(res, 409, error("model_not_published",
                        "模型「" + modelName + "」没有已发布版本，无法试算", java.util.Map.of()));
                return;
            }
            try {
                model = ModelStore.validate(published.doc());
            } catch (IllegalArgumentException e) {
                respond(res, 400, error("bad_doc", e.getMessage(), java.util.Map.of()));
                return;
            }
        }

        if (metricName != null && model != null) {
            var m = model.metric(metricName).orElse(null);
            if (m == null) {
                respond(res, 404, error("unknown_metric",
                        "模型里没有指标：" + metricName,
                        java.util.Map.of("available", model.metrics().keySet())));
                return;
            }
            out.put("metricVerdict",
                    policy.canUseMetric(who, model, m) == com.cairn.spec.auth.AccessPolicy.Verdict.ALLOW
                            ? "ALLOW" : "DENY");
            out.put("metricExplain", rp.explain(who, metricName, null));
        }

        if (datasetName != null && model != null) {
            var d = model.dataset(datasetName).orElse(null);
            if (d == null) {
                respond(res, 404, error("unknown_dataset",
                        "模型里没有表：" + datasetName,
                        java.util.Map.of("available", model.datasets().keySet())));
                return;
            }
            out.put("datasetVerdict",
                    policy.canUseDataset(who, model, d) == com.cairn.spec.auth.AccessPolicy.Verdict.ALLOW
                            ? "ALLOW" : "DENY");
            out.put("datasetExplain", rp.explain(who, null, datasetName));

            // 行级作用域 —— 这是最容易被配错的地方（属性引用拼错、
            // 字段名不存在），必须能当场看到
            var scope = policy.rowScope(who, model, d);

            // 行级条件里的字段**必须在模型里存在**。不存在的话查询会在
            // 规划期报 POLICY_MISCONFIGURED —— 那看起来像引擎坏了，
            // 其实是策略写错。在这里当场指出来，比等用户去查一次好得多。
            if (scope instanceof com.cairn.spec.auth.RowScope.Restricted rr) {
                ArrayNode bad = out.putArray("badRowFields");
                for (var f : rr.filters()) {
                    int dot = f.field().indexOf('.');
                    String ds = dot < 0 ? datasetName : f.field().substring(0, dot);
                    String fn = dot < 0 ? f.field() : f.field().substring(dot + 1);
                    var target = model.dataset(ds).orElse(null);
                    if (target == null) {
                        bad.add(f.field() + "（模型里没有表 " + ds + "）");
                    } else if (target.field(fn) == null) {
                        bad.add(f.field() + "（表 " + ds + " 里没有字段 " + fn + "）");
                    }
                }
            }
            ObjectNode s = out.putObject("rowScope");
            if (scope instanceof com.cairn.spec.auth.RowScope.Restricted r) {
                s.put("kind", "RESTRICTED");
                ArrayNode fs = s.putArray("filters");
                for (var f : r.filters()) {
                    ObjectNode fo = fs.addObject();
                    fo.put("field", f.field());
                    fo.put("operator", f.operator().name());
                    fo.put("value", renderValue(f.value()));
                }
            } else if (scope instanceof com.cairn.spec.auth.RowScope.Unrestricted) {
                s.put("kind", "UNRESTRICTED");
            } else {
                s.put("kind", "DENIED");
                s.put("why", "这个身份在这张表上一行都看不到 —— "
                        + "可能是规则没命中，或行级条件引用的属性这个身份没有");
            }

            // 脱敏列。**必须显示** —— 用户会以为「ALLOW 就是看到原值」，
            // 而这里可能已经悄悄遮了几列。不显示的话，他会拿一个被遮的
            // 金额去做判断，然后发现数字对不上。
            var masked = policy.maskedFields(who, model, d);
            ArrayNode ms = out.putArray("maskedFields");
            masked.forEach(ms::add);
        }

        // 只填了身份、没填模型/表/指标。
        //
        // 直接把上面那个空壳返回去，界面会渲染成一个**空的判定框** ——
        // 用户点了「试算」却什么也看不到，以为按钮坏了。
        // 先试算没选表时，判 determinate 的就是「这个人匹配了哪几条规则」。
        // 这本身是有用的答案：能回答「我这条规则对这个身份到底有没有生效」。
        if (metricName == null && datasetName == null) {
            ArrayNode matched = out.putArray("matchedRules");
            int n = 0;
            for (var r : rp.rules()) {
                // 规则对「有没有可能匹配这个身份」的判定要先于资源 ——
                // 这里没有资源，只能按角色判。
                if (r.roles().isEmpty() || who.roles().stream().anyMatch(r.roles()::contains)) {
                    ObjectNode ro = matched.addObject();
                    ro.put("name", r.name());
                    ro.put("effect", r.effect().name().toLowerCase());
                    ro.put("roles", r.roles().isEmpty()
                            ? "所有人" : String.join(", ", r.roles()));
                    if (r.dataset() != null) {
                        ro.put("dataset", r.dataset());
                    }
                    if (r.metric() != null) {
                        ro.put("metric", r.metric());
                    }
                    n++;
                }
            }
            out.put("matchedCount", n);
            out.put("note", n == 0
                    ? "这个身份没有匹配任何规则 —— 按 default: "
                            + rp.fallback().name().toLowerCase() + " 处理。"
                            + "要试算具体资源，请在上面填「模型」或「表」。"
                    : "这个身份匹配了 " + n + " 条规则。"
                            + "要看某张表上的最终判定，请在上面填「模型」与「表」。");
        }

        respond(res, 200, out);
    }

    /**
     * 把过滤条件的值渲染成给人看的样子。
     *
     * <p>不能直接 {@code String.valueOf} —— {@code Value} 是 record，
     * 那会输出 {@code Text[value=east]}，界面上像是程序崩了。
     */
    private static String renderValue(com.cairn.spec.ir.Filter.Value v) {
        return switch (v) {
            case com.cairn.spec.ir.Filter.Value.Text t -> t.value();
            case com.cairn.spec.ir.Filter.Value.Number n ->
                    n.value() == Math.rint(n.value())
                            ? String.valueOf((long) n.value())
                            : String.valueOf(n.value());
            case com.cairn.spec.ir.Filter.Value.Bool b -> String.valueOf(b.value());
            case com.cairn.spec.ir.Filter.Value.Null ignored -> "NULL";
            case com.cairn.spec.ir.Filter.Value.List l -> l.items().stream()
                    .map(ModelAdminServer::renderValue)
                    .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
            // 层级值要显式写出「哪棵树、从哪出发」—— 只显示种子会让
            // 界面上的条件看起来像普通的 IN，而它展开出来是一整棵子树。
            case com.cairn.spec.ir.Filter.Value.Hierarchy h ->
                    h.concept() + " 树上从 " + renderValue(h.seed()) + " 出发";
        };
    }

    /** 解析 query string。值不做 URL 解码 —— 调用方传的是模型里的标识符。 */
    private static java.util.Map<String, String> queryParams(AdminRequest req) {
        String q = req.query();
        if (q == null || q.isBlank()) {
            return java.util.Map.of();
        }
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String pair : q.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) {
                out.put(pair.substring(0, i), pair.substring(i + 1));
            }
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 工具
    // ────────────────────────────────────────────────────────

    /**
     * 与 {@link #queryParams} 相同，但做 URL 解码。
     *
     * <p>两个版本并存是刻意的：模型名、字段名是标识符，不该被解码
     * （模型名里出现 {@code +} 时解码会把它变成空格）；
     * 而搜索关键字是自然语言，必须解码。
     */
    private static java.util.Map<String, String> decodedQueryParams(AdminRequest req) {
        java.util.Map<String, String> raw = queryParams(req);
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(k,
                java.net.URLDecoder.decode(v, java.nio.charset.StandardCharsets.UTF_8)));
        return out;
    }

    private static JsonNode readBody(AdminRequest req) throws IOException {
        try (InputStream in = req.body()) {
            byte[] bytes = in.readAllBytes();
            if (bytes.length == 0) {
                return JSON.createObjectNode();
            }
            return JSON.readTree(bytes);
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        if (v == null || v.isNull() || v.asText().isBlank()) {
            throw new IllegalArgumentException("缺少字段：" + key);
        }
        return v.asText();
    }

    /** 可缺省的文本字段。缺失、null、空白都返回 null。 */
    private static String optional(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText();
        return s.isBlank() ? null : s;
    }

    private static String textOr(JsonNode n, String key, String fallback) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || v.isNull() ? fallback : v.asText();
    }

    private static List<String> strings(JsonNode n) {
        if (n == null || !n.isArray()) {
            return List.of();
        }
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode x : n) {
            if (x.isTextual()) {
                out.add(x.asText());
            }
        }
        return out;
    }

    private static ObjectNode error(String code, String message,
                                    java.util.Map<String, ?> extra) {
        ObjectNode out = JSON.createObjectNode();
        out.put("status", "error");
        out.put("code", code);
        out.put("message", message);
        if (!extra.isEmpty()) {
            ObjectNode ex = out.putObject("details");
            extra.forEach((k, v) -> {
                if (v instanceof Integer i) {
                    ex.put(k, i);
                } else {
                    ex.put(k, String.valueOf(v));
                }
            });
        }
        return out;
    }

    private static void respond(AdminResponse res, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        res.header("Content-Type", "application/json; charset=utf-8");
        res.status(status);
        try (OutputStream out = res.body()) {
            out.write(bytes);
        }
    }

}
