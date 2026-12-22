package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.HikariPooledDataSources;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cairn 运行时配置，绑定自 {@code application.yml} 的 {@code cairn.*} 前缀。
 *
 * <h2>环境变量仍然可用</h2>
 *
 * <p>Spring Boot 的宽松绑定把环境变量映射到同一棵属性树：
 * {@code CAIRN_JDBC_URL} → {@code cairn.jdbc.url}、
 * {@code CAIRN_POOL_SIZE} → {@code cairn.pool.size}。
 * Cairn 自有库（模型、本体、策略、数据源注册表、审计）统一由
 * {@code spring.datasource.*} / {@code SPRING_DATASOURCE_*} 管理。
 * 环境变量优先级高于 {@code application.yml}。
 *
 * <p>密码字段没有默认值，也不建议写进配置文件 —— 用环境变量覆盖。
 *
 * <h2>为什么用 record</h2>
 *
 * <p>配置读出来之后不该被修改；嵌套 record 与 yml 的层级一一对应，
 * 比散落各处的 {@code System.getenv} 更容易一眼看全。
 *
 * @param jdbc     业务库（单通配兜底）
 * @param pool     业务库连接池默认值
 * @param audit    审计脱敏字段
 * @param ontology 本体文件
 * @param secret   密码加密主密钥
 * @param iam      iam-platform 用户/组织/角色/账号体系接入
 * @param cluster  多实例运行态同步（共享同一个 Cairn 库）
 * @param mcp      MCP 的 HTTP/SSE 传输（运维与工程接入）
 */
@ConfigurationProperties(prefix = "cairn")
public record CairnProperties(
        @DefaultValue Jdbc jdbc,
        @DefaultValue Pool pool,
        @DefaultValue Audit audit,
        @DefaultValue Ontology ontology,
        @DefaultValue Secret secret,
        @DefaultValue Iam iam,
        @DefaultValue Cluster cluster,
        @DefaultValue Mcp mcp) {

    private static final Logger log = LoggerFactory.getLogger(CairnProperties.class);

    /** 方言推断的日志只打一次 —— 这个方法会被多处调用。 */
    private static final AtomicBoolean LOGGED_DIALECT_ONCE = new AtomicBoolean(false);

    public CairnProperties {
        jdbc = jdbc == null ? Jdbc.empty() : jdbc;
        pool = pool == null ? new Pool(10, 2, 10_000, 600_000, 1_800_000) : pool;
        audit = audit == null ? Audit.empty() : audit;
        ontology = ontology == null ? new Ontology(null) : ontology;
        secret = secret == null ? Secret.empty() : secret;
        iam = iam == null ? Iam.disabled() : iam;
        cluster = cluster == null ? Cluster.defaults() : cluster;
        mcp = mcp == null ? Mcp.defaults() : mcp;
    }

    /**
     * MCP 的 HTTP/SSE 传输配置（与 {@code cairn serve} 同端口）。
     *
     * <p>Streamable HTTP 挂 {@code /mcp}（POST/GET/DELETE 单端点，2025-03-26 起）；
     * 旧版 HTTP+SSE 挂 {@code /sse} + {@code /mcp/message}（2024-11-05 客户端）。
     * 两者共享和 stdio 相同的 9 个工具、同一个 Cairn 库（模型/策略/数据源/审计），
     * 区别是身份来自传输层：IAM 开启时只认已认证主体，关闭时读 {@code X-Cairn-*} 头。
     *
     * @param enabled       是否启用（默认 true；stdio 入口不受影响）
     * @param sseEnabled    是否同时提供旧版 HTTP+SSE 传输
     * @param keepAliveMs   会话保活 ping 间隔（毫秒）；默认 0 关闭（SDK 的保活
     *                      对 Streamable HTTP 的会话流支持不完整，开了会在会话上没有
     *                      监听流时反复失败刷日志）
     */
    public record Mcp(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("true") boolean sseEnabled,
            @DefaultValue("0") long keepAliveMs) {

        public Mcp {
            if (keepAliveMs < 0) {
                keepAliveMs = 0;
            }
        }

        public static Mcp defaults() {
            return new Mcp(true, true, 0);
        }

        /** 关闭 MCP HTTP/SSE 传输。 */
        public static Mcp disabled() {
            return new Mcp(false, false, 0);
        }
    }

    /** 一组 JDBC 连接参数。 */
    public record Jdbc(@DefaultValue("") String url, @DefaultValue("") String user,
                       @DefaultValue("") String password, @DefaultValue("") String dialect) {

        public Jdbc {
            url = url == null || url.isBlank() ? null : url.trim();
            user = user == null ? "" : user;
            password = password == null ? "" : password;
            dialect = dialect == null ? "" : dialect.trim();
        }

        public static Jdbc empty() {
            return new Jdbc(null, "", "", "");
        }

        public boolean configured() {
            return url != null;
        }
    }

    /** 业务库连接池参数。 */
    public record Pool(
            @DefaultValue("10") int size,
            @DefaultValue("2") int minIdle,
            @DefaultValue("10000") long connectionTimeoutMs,
            @DefaultValue("600000") long idleTimeoutMs,
            @DefaultValue("1800000") long maxLifetimeMs) {

        public DataSourceConfig.PoolSettings toSettings() {
            return new DataSourceConfig.PoolSettings(
                    size, minIdle, connectionTimeoutMs, idleTimeoutMs, maxLifetimeMs);
        }
    }

    /**
     * 审计参数。审计表 {@code cairn_audit} 与配置表同库（ADR-0035），
     * 不再有独立的审计库连接配置；这里只保留脱敏字段。
     */
    public record Audit(@DefaultValue("") String sensitiveFields) {

        public Audit {
            sensitiveFields = sensitiveFields == null ? "" : sensitiveFields;
        }

        public static Audit empty() {
            return new Audit("");
        }

        /** 逗号分隔的脱敏字段名。 */
        public Set<String> sensitiveFieldSet() {
            Set<String> out = new LinkedHashSet<>();
            for (String s : sensitiveFields.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }
    }

    /** 本体文件配置。 */
    public record Ontology(@DefaultValue("") String file) {
        public Ontology {
            file = file == null || file.isBlank() ? null : file.trim();
        }
    }

    /**
     * 主密钥配置。用于加密数据源密码（AES-256-GCM）。
     *
     * <p>环境变量 {@code CAIRN_MASTER_KEY}（Base64 的 32 字节密钥）或
     * {@code CAIRN_MASTER_KEY_FILE}（指向密钥文件）优先。
     */
    public record Secret(
            @DefaultValue("") String masterKey,
            @DefaultValue("") String masterKeyFile) {

        public Secret {
            masterKey = masterKey == null ? "" : masterKey.trim();
            masterKeyFile = masterKeyFile == null ? "" : masterKeyFile.trim();
        }

        public static Secret empty() {
            return new Secret("", "");
        }
    }

    /**
     * iam-platform 接入配置（ADR-0038）。
     *
     * <p>{@code enabled=false}（默认）时保留旧的 {@code X-Cairn-*} 头身份模式；
     * 开启后 Bearer 内省与浏览器 OAuth2(PKCE) 登录成为唯一身份来源，
     * 未认证请求一律 401，伪造的 header 被忽略。
     *
     * @param enabled               是否启用 IAM 认证
     * @param baseUrl               IAM 服务地址（authorization/token/principal 端点前缀）
     * @param appCode               上报/应用编码（iam_app.app_code）
     * @param serviceClientId       服务客户端（client_credentials）id
     * @param serviceClientSecret   服务客户端密钥（只从环境变量注入）
     * @param webClientId           浏览器客户端（authorization_code + PKCE）id
     * @param webClientSecret       浏览器客户端密钥（只从环境变量注入）
     * @param redirectUri           浏览器回调地址（必须与 IAM 登记一致）
     * @param introspectCacheSeconds 令牌内省缓存秒数
     * @param sessionStore          会话存储：redis（默认）或 memory（测试用）
     * @param dataSources           IAM DATA 权限维度桥接：模型数据集名 → IAM 维度码
     *                              （如 {@code orders: order.data.orgScope}）。
     *                              为空表示不启用（默认关闭），由策略自身表达数据范围。
     */
    public record Iam(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("http://127.0.0.1:9000") String baseUrl,
            @DefaultValue("cairn") String appCode,
            @DefaultValue("") String serviceClientId,
            @DefaultValue("") String serviceClientSecret,
            @DefaultValue("cairn-app") String webClientId,
            @DefaultValue("") String webClientSecret,
            @DefaultValue("http://127.0.0.1:18090/bff/callback") String redirectUri,
            @DefaultValue("30") long introspectCacheSeconds,
            @DefaultValue("redis") String sessionStore,
            @DefaultValue java.util.Map<String, String> dataSources) {

        public Iam {
            baseUrl = trimTrailingSlash(baseUrl == null || baseUrl.isBlank()
                    ? "http://127.0.0.1:9000" : baseUrl.trim());
            appCode = appCode == null || appCode.isBlank() ? "cairn" : appCode.trim();
            serviceClientId = serviceClientId == null ? "" : serviceClientId.trim();
            serviceClientSecret = serviceClientSecret == null ? "" : serviceClientSecret;
            webClientId = webClientId == null || webClientId.isBlank()
                    ? "cairn-app" : webClientId.trim();
            webClientSecret = webClientSecret == null ? "" : webClientSecret;
            redirectUri = redirectUri == null || redirectUri.isBlank()
                    ? "http://127.0.0.1:18090/bff/callback" : redirectUri.trim();
            if (introspectCacheSeconds <= 0) {
                introspectCacheSeconds = 30;
            }
            sessionStore = "memory".equalsIgnoreCase(sessionStore) ? "memory" : "redis";
            java.util.LinkedHashMap<String, String> cleaned = new java.util.LinkedHashMap<>();
            if (dataSources != null) {
                dataSources.forEach((k, v) -> {
                    if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                        cleaned.put(k.trim(), v.trim());
                    }
                });
            }
            dataSources = java.util.Map.copyOf(cleaned);
        }

        public static Iam disabled() {
            return new Iam(false, "http://127.0.0.1:9000", "cairn", "", "",
                    "cairn-app", "", "http://127.0.0.1:18090/bff/callback", 30, "redis",
                    java.util.Map.of());
        }

        private static String trimTrailingSlash(String s) {
            return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        }

        /** 授权端点。写字面量避免启动期 discovery 失败。 */
        public String authorizationUri() {
            return baseUrl + "/oauth2/authorize";
        }

        public String tokenUri() {
            return baseUrl + "/oauth2/token";
        }

        public String userInfoUri() {
            return baseUrl + "/iam/principal";
        }
    }

    /**
     * 多实例运行态同步配置（ADR-0039）。
     *
     * <p>多个 Cairn 实例共享同一个 Cairn 库时，每个实例都会定期（以及在每个
     * 查询/配置台请求前）比较库里的策略 rev、生效本体版本、数据源注册表指纹，
     * 有变化就热替换。单实例部署也受益（无变化时只是一次轻量查询）。
     *
     * @param syncIntervalMs 后台轮询间隔（毫秒）；{@code <=0} 关闭定时轮询，只按请求同步
     * @param syncOnRequest  是否在每个查询/配置台请求前先同步
     */
    public record Cluster(
            @DefaultValue("2000") long syncIntervalMs,
            @DefaultValue("true") boolean syncOnRequest) {

        public static Cluster defaults() {
            return new Cluster(2000, true);
        }
    }

    /** 方言解析结果。{@code inferred} 只用于决定要不要打日志。 */
    public record DialectResolution(SqlDialect dialect, boolean inferred, String error) {
    }

    /**
     * 方言解析的纯函数版本 —— 好测。
     *
     * <p>规则：显式配置优先；没配置按 JDBC URL 前缀推断；推断不出来就报错。
     *
     * <p>**最后一步不能落到默认值。** 之前无条件默认 postgresql，
     * 连 MySQL 数据源都当 PG 处理 —— 生成的 {@code "col"} 在 MySQL 里
     * 只是字符串字面量，查询全部失败，而日志显示「postgresql」，
     * 排查的人根本想不到问题在方言上。
     */
    public static DialectResolution resolveDialect(String configured, String url) {
        if (configured != null && !configured.isBlank()) {
            try {
                return new DialectResolution(SqlDialect.of(configured), false, null);
            } catch (IllegalArgumentException e) {
                return new DialectResolution(null, false, e.getMessage());
            }
        }
        if (url == null || url.isBlank()) {
            // 没有数据源：方言用不到，给个值让调用方不必判空
            return new DialectResolution(SqlDialect.POSTGRESQL, false, null);
        }
        String lower = url.toLowerCase(Locale.ROOT);
        String inferred = lower.startsWith("jdbc:mysql:") ? "mysql"
                : lower.startsWith("jdbc:postgresql:") ? "postgresql"
                : lower.startsWith("jdbc:doris:") ? "doris"
                : null;
        if (inferred == null) {
            return new DialectResolution(null, false,
                    "无法从 cairn.jdbc.url 推断方言。"
                            + "请显式设置 cairn.jdbc.dialect（环境变量 CAIRN_JDBC_DIALECT，"
                            + "可选 mysql / postgresql / doris）");
        }
        return new DialectResolution(SqlDialect.of(inferred), true, null);
    }

    /**
     * 业务库方言。按配置显式值或 JDBC URL 推断；推断失败抛异常。
     *
     * @throws IllegalStateException 推断失败
     */
    public SqlDialect jdbcDialect() {
        var r = resolveDialect(jdbc.dialect(), jdbc.url());
        if (r.error() != null) {
            throw new IllegalStateException(r.error());
        }
        if (r.inferred() && LOGGED_DIALECT_ONCE.compareAndSet(false, true)) {
            log.info("方言未配置，按 JDBC URL 推断为：{}", r.dialect().name());
        }
        return r.dialect();
    }

    /**
     * 业务数据源。没配 {@code cairn.jdbc.url} 时返回空的 {@link DataSources}。
     *
     * <p>用通配名 {@code "*"} —— 模型是动态的，启动时不知道
     * 会有哪些 dataset。查询时按模型里 dataset 的 source 前缀匹配，
     * 匹配不到才回落到通配。
     */
    public DataSources dataSources() {
        if (!jdbc.configured()) {
            return new DataSources(List.of());
        }
        SqlDialect dialect = jdbcDialect();
        var poolSettings = pool.toSettings();

        Set<String> names = new LinkedHashSet<>();
        names.add("*");
        log.info("数据源：{}（{}，池 {}）", names, dialect.name(), poolSettings.maxPoolSize());
        var configs = names.stream()
                .map(n -> new DataSourceConfig(
                        n, dialect, jdbc.url(), jdbc.user(), jdbc.password(), poolSettings))
                .toList();
        return new HikariPooledDataSources(configs);
    }
}
