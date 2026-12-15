package com.liusongbo.cairn.web;

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.web.audit.AuditRecord;
import com.liusongbo.cairn.web.spring.CairnSpringConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 查询服务的启动器（Spring Boot）。
 *
 * <h2>为什么改成 Spring Boot</h2>
 *
 * <p>早先用 JDK 自带的 {@code com.sun.net.httpserver}：两个端点、JSON 进出、
 * 无状态，够用。但随着配置台长到 27 条路由、50 个 handler，手写路由与
 * 手写 JSON 序列化变成主要维护成本 —— 每加一个端点都要复制一段
 * 「判方法 → 读 body → 写响应头」。
 *
 * <p>更实际的原因是**接入**：企业里部署一个 Java 服务，默认期待的是
 * Spring Boot 那套（外部化配置、actuator、优雅停机、可执行 jar）。
 * 一个裸 HttpServer 的进程在运维眼里是个黑盒。
 *
 * <h2>这个类只做启动</h2>
 *
 * <p>端点在 {@link com.liusongbo.cairn.web.spring.CairnQueryController}，
 * 编译与执行的业务在 {@link com.liusongbo.cairn.web.spring.CairnQueryService}。
 * 保留 {@code start(...)} 这组静态方法是为了让既有测试不必改写 ——
 * 它们用真 HTTP 客户端打，与实现无关。
 *
 * <h2>两个端点</h2> * <h2>两个端点</h2>
 *
 * <ul>
 *   <li>{@code POST /compile} —— 编译查询，返回 SQL 或拒绝原因</li>
 *   <li>{@code GET /health} —— 存活探针</li>
 * </ul>
 *
 * <h2>身份从哪里来</h2>
 *
 * <p>本服务**不做认证**。它信任调用方传来的身份头
 * （{@code X-Cairn-User}、{@code X-Cairn-Roles}、{@code X-Cairn-*}）。
 *
 * <p>这是刻意的：认证是网关的职责，语义层不该重新发明一套。
 * 但**部署时必须把它放在可信网关之后** —— 否则任何人都能伪造身份头。
 * 这一点写在 {@link #CairnServer} 的启动日志里。
 */
public final class CairnServer {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(CairnServer.class);


    /** 模型来源。文件加载时是固定一个；Web 平台用 StoreBackedProvider（ADR-0010）。 */
    private final com.liusongbo.cairn.web.config.ModelProvider modelProvider;
    /**
     * 生效中的权限策略。
     *
     * <p><b>必须可变</b>，理由与 {@link #ontology} 相同：运维在配置台里
     * 改完策略，查询侧要立即用新的。之前这里是 final，改完策略得重启
     * 服务 —— 而运维会以为改生效了，于是「我刚配的权限没起作用」
     * 变成一次安全事故的成因。
     *
     * <p>用 volatile 而不是锁：读多写极少，策略对象本身不可变。
     */
    private volatile AccessPolicy policy;
    /** Spring 上下文。{@code stop()} 关它，连带关掉内嵌 Tomcat 与所有 bean。 */
    private final ConfigurableApplicationContext context;
    /**
     * 执行器。**为 null 时 {@code /query} 返回 503** ——
     * 没配数据源的服务只能编译，不能执行。见 ADR-0008。
     */
    private final com.liusongbo.cairn.exec.QueryRunner runner;
    /** 审计。默认 noop —— 不配就是没有，不会因为「忘了配」而假装有。 */
    private final com.liusongbo.cairn.web.audit.AuditSink audit;
    /** 数据源池，服务停止时要关。可能为 null。 */
    private final AutoCloseable poolToClose;
    /** 本体。空本体表示不启用概念闭包展开（ADR-0013）。 */
    /**
     * 生效中的本体。
     *
     * <p>**必须可变**：配置台里发布一个新本体后，查询侧要立即用新的。
     * 之前这里是 final，发布后配置台自己刷新了，查询服务还拿着启动时那份 ——
     * 用户在界面上看到「已发布」，去查询发现按父概念筛没展开，
     * 以为本体功能坏了。重启才生效，而他不会想到要重启。
     *
     * <p>用 {@code volatile} 而不是锁：读多写极少，且本体对象本身不可变，
     * 换引用就够了。
     */
    private volatile com.liusongbo.cairn.ontology.Ontology ontology;

    /**
     * 请求没写 {@code dialect} 时用的方言。
     *
     * <p><b>不能写死 postgresql。</b> 服务连的是 MySQL 数据源、却按 PG 生成
     * 双引号标识符时，MySQL 会把它当字符串字面量或直接报语法错 ——
     * 查询全部失败，而错误信息里只看到一段带双引号的 SQL，
     * 看不出「方言选错了」。
     */
    private final SqlDialect defaultDialect;

    private CairnServer(com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                        AccessPolicy policy, ConfigurableApplicationContext context,
                        com.liusongbo.cairn.exec.QueryRunner runner,
                        com.liusongbo.cairn.web.audit.AuditSink audit,
                        AutoCloseable poolToClose) {
        this(modelProvider, policy, context, runner, audit, poolToClose,
                com.liusongbo.cairn.ontology.Ontology.empty(), SqlDialect.POSTGRESQL);
    }

    private CairnServer(com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                        AccessPolicy policy, ConfigurableApplicationContext context,
                        com.liusongbo.cairn.exec.QueryRunner runner,
                        com.liusongbo.cairn.web.audit.AuditSink audit,
                        AutoCloseable poolToClose,
                        com.liusongbo.cairn.ontology.Ontology ontology,
                        SqlDialect defaultDialect) {
        this.ontology = ontology == null
                ? com.liusongbo.cairn.ontology.Ontology.empty() : ontology;
        this.defaultDialect = defaultDialect == null
                ? SqlDialect.POSTGRESQL : defaultDialect;
        this.modelProvider = modelProvider;
        this.policy = policy == null ? Policies.denyAll() : policy;
        this.context = context;
        this.runner = runner;
        this.audit = audit;
        this.poolToClose = poolToClose;
    }

    /**
     * 起一个服务。
     *
     * @param port   端口。0 表示随机（测试用）
     * @param model  语义模型
     * @param policy 权限策略。**默认给 denyAll** —— 见 start 的重载
     */
    public static CairnServer start(int port, SemanticModel model, AccessPolicy policy)
            throws IOException {
        return start(port, model, policy, null);
    }

    /**
     * 起服务，带执行能力。
     *
     * @param runner 执行器。为 null 时 {@code /query} 返回 503 ——
     *               没配数据源的服务只能编译
     */
    public static CairnServer start(int port, SemanticModel model, AccessPolicy policy,
                                    com.liusongbo.cairn.exec.QueryRunner runner)
            throws IOException {
        return start(port, com.liusongbo.cairn.web.config.ModelProvider.of(model), policy, runner,
                com.liusongbo.cairn.web.audit.AuditSink.noop(), null);
    }

    /** 用固定模型起服务（文件加载场景）。 */
    public static CairnServer start(int port, SemanticModel model, AccessPolicy policy,
                                    com.liusongbo.cairn.exec.QueryRunner runner,
                                    com.liusongbo.cairn.web.audit.AuditSink audit,
                                    AutoCloseable poolToClose) throws IOException {
        return start(port, com.liusongbo.cairn.web.config.ModelProvider.of(model), policy, runner,
                audit, poolToClose);
    }

    /**
     * 起服务，带审计与可关闭的资源。
     *
     * @param audit       审计写入器。**为 null 时用 noop** ——
     *                    不配就是没有审计，不假装有
     * @param poolToClose 服务停止时要关的资源（连接池）。可为 null
     */
    public static CairnServer start(int port,
                                    com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                                    AccessPolicy policy,
                                    com.liusongbo.cairn.exec.QueryRunner runner,
                                    com.liusongbo.cairn.web.audit.AuditSink audit,
                                    AutoCloseable poolToClose)
            throws IOException {
        return start(port, modelProvider, policy, runner, audit, poolToClose,
                com.liusongbo.cairn.ontology.Ontology.empty());
    }

    /** 带本体的启动。本体决定「按父概念筛选」是否自动展开成子概念（ADR-0013）。 */
    public static CairnServer start(int port,
                                    com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                                    AccessPolicy policy,
                                    com.liusongbo.cairn.exec.QueryRunner runner,
                                    com.liusongbo.cairn.web.audit.AuditSink audit,
                                    AutoCloseable poolToClose,
                                    com.liusongbo.cairn.ontology.Ontology ontology)
            throws IOException {
        return start(port, modelProvider, policy, runner, audit, poolToClose,
                ontology, SqlDialect.POSTGRESQL);
    }

    /**
     * 带本体与默认方言的启动。
     *
     * @param defaultDialect 请求没写 {@code dialect} 时用的方言。
     *                       应当与数据源实际连的库一致 —— 见字段注释
     */
    public static CairnServer start(int port,
                                    com.liusongbo.cairn.web.config.ModelProvider modelProvider,
                                    AccessPolicy policy,
                                    com.liusongbo.cairn.exec.QueryRunner runner,
                                    com.liusongbo.cairn.web.audit.AuditSink audit,
                                    AutoCloseable poolToClose,
                                    com.liusongbo.cairn.ontology.Ontology ontology,
                                    SqlDialect defaultDialect)
            throws IOException {
        // 端口 0 表示随机 —— 测试用。Spring Boot 支持，事后从上下文读回实际端口。
        //
        // 用 SpringApplicationBuilder + 单例 bean 注册，而不是让 Spring 扫包
        // 再自己构造依赖：这组 start() 的调用方（测试、Main）已经把对象
        // 造好了，包括测试里的匿名 AccessPolicy 与 H2 连接池。
        // 让 Spring 重新构造会拿不到那些对象，而且会连到真实数据源。
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(CairnSpringConfig.class)
                .web(WebApplicationType.SERVLET)
                .properties(
                        "server.port=" + port,
                        "spring.main.banner-mode=off",
                        "cairn.default-dialect=" + defaultDialect.name())
                .initializers((ConfigurableApplicationContext c) -> {
                    var bf = c.getBeanFactory();
                    bf.registerSingleton("cairnModelProvider", modelProvider);
                    bf.registerSingleton("cairnPolicy",
                            policy == null ? Policies.denyAll() : policy);
                    bf.registerSingleton("cairnAudit",
                            audit == null ? com.liusongbo.cairn.web.audit.AuditSink.noop() : audit);
                    bf.registerSingleton("cairnOntology",
                            ontology == null ? com.liusongbo.cairn.ontology.Ontology.empty() : ontology);
                    if (runner != null) {
                        bf.registerSingleton("cairnQueryRunner", runner);
                    }
                    if (poolToClose != null) {
                        bf.registerSingleton("cairnPool", poolToClose);
                    }
                })
                .run();

        CairnServer s = new CairnServer(modelProvider, policy, ctx, runner,
                audit == null ? com.liusongbo.cairn.web.audit.AuditSink.noop() : audit,
                poolToClose, ontology, defaultDialect);

        log.info("监听 :{}", s.port());
        // 安全提示用 WARN 而不是 INFO —— 它们说的是风险，
        // 被默认级别藏起来就等于没说（ADR-0012）
        log.warn("本服务不做认证，信任 X-Cairn-* 身份头。"
                + "部署时必须放在可信网关之后，否则身份可被伪造。");
        if (policy == Policies.open() || isOpenLike(policy)) {
            log.warn("当前策略可能是全放行，仅适用于本地开发。");
        }
        return s;
    }

    /** 便捷：全拒策略。没配策略时的安全默认。 */
    public static CairnServer start(int port, SemanticModel model) throws IOException {
        return start(port, model, Policies.denyAll());
    }

    private static boolean isOpenLike(AccessPolicy p) {
        // 粗略判断：对匿名主体放行 revenue 之类无从判断，这里只对比 identity
        return p == Policies.open();
    }

    /**
     * 换掉生效中的本体。配置台发布本体后调用。
     *
     * @param o 新本体。null 视为空本体
     * @return 换之前的本体（可用于回滚）
     */
    public com.liusongbo.cairn.ontology.Ontology swapOntology(com.liusongbo.cairn.ontology.Ontology o) {
        var prev = this.ontology;
        this.ontology = o == null ? com.liusongbo.cairn.ontology.Ontology.empty() : o;
        // 与 swapPolicy 同一个理由：查询走 Spring 里的那份。
        try {
            context.getBean(com.liusongbo.cairn.web.spring.CairnQueryService.class)
                    .swapOntology(this.ontology);
        } catch (RuntimeException e) {
            log.warn("同步本体到查询服务失败：{}", e.getMessage());
        }
        log.info("查询侧本体已更新：{}（{} 个概念）",
                this.ontology.name(), this.ontology.concepts().size());
        return prev;
    }

    public int port() {
        // 从 Spring 上下文读实际端口 —— 传 0 时由 Tomcat 分配，
        // 只有上下文知道最终值。
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    /**
     * 换掉生效中的权限策略。配置台保存策略后调用。
     *
     * <p>与 {@link #swapOntology} 同一个理由：不换的话，运维改完策略
     * 得重启才生效 —— 而他不会知道要重启，于是「配了但没起作用」
     * 变成一次安全事故的成因。
     *
     * @param p 新策略。**null 视为全拒** —— 不是「保持不变」。
     *          传 null 通常意味着调用方拿不到策略，那必须落到最安全的一边
     * @return 换之前的策略
     */
    public AccessPolicy swapPolicy(AccessPolicy p) {
        var prev = this.policy;
        this.policy = p == null ? Policies.denyAll() : p;
        // **必须同时更新 Spring 容器里的那份**。
        //
        // 查询请求走的是 CairnQueryService（Spring bean），不是这个类里的
        // policy 字段 —— 那个字段只用于日志与回滚。只改这里的话，
        // 配置台显示「已保存 15 条规则」，查询侧用的还是启动时那份全拒。
        // 这类不一致查起来极费劲：日志说更新了，行为说没更新。
        try {
            context.getBean(com.liusongbo.cairn.web.spring.CairnQueryService.class)
                    .swapPolicy(this.policy);
        } catch (RuntimeException e) {
            log.warn("同步策略到查询服务失败：{}", e.getMessage());
        }
        String desc = this.policy instanceof com.liusongbo.cairn.spec.auth.RuleBasedPolicy r
                ? r.rules().size() + " 条规则"
                : this.policy.getClass().getSimpleName();
        log.info("查询侧权限策略已更新：{}", desc);
        return prev;
    }

    public void stop() {
        // 先关 Spring：内嵌 Tomcat 停止接收新请求、等在途请求完成（优雅停机）。
        // 再关连接池 —— 顺序不能反，反了的话在途查询会撞上已关闭的连接。
        try {
            context.close();
        } catch (RuntimeException e) {
            log.warn("关闭 Spring 上下文失败：{}", e.getMessage());
        }
        // 关连接池。**必须关** —— 不关的话那些连接会一直挂在数据库上，
        // 直到被服务端超时踢掉。重启几次之后数据库的连接数就翻倍了。
        if (poolToClose != null) {
            try {
                poolToClose.close();
            } catch (Exception e) {
                log.warn("关闭连接池失败：{}", e.getMessage());
            }
        }
    }

}
