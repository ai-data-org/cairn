package com.liusongbo.cairn.web.bootstrap;

import com.liusongbo.cairn.web.CairnApplication;
import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.HikariPooledDataSources;
import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.config.CairnConfig;
import com.liusongbo.cairn.web.util.CairnDatabase;
import com.liusongbo.cairn.web.service.DataSourceService;
import com.liusongbo.cairn.web.util.CairnSeed;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.util.SchemaInitializer;
import com.liusongbo.cairn.web.service.StoreBackedProvider;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;
import com.liusongbo.cairn.web.mapper.CairnDataSourceMapper;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.util.LocalMasterKeyCipher;
import com.liusongbo.cairn.web.util.SecretCipher;

import javax.sql.DataSource;

/**
 * 启动入口（单模式：Cairn 统一库）。
 *
 * <pre>
 *   cairn serve [--port 8080] [--open]
 * </pre>
 *
 * <p>模型、本体、策略、数据源注册表、审计全部存在同一套 Cairn 库里，
 * 由 {@code spring.datasource.*}（{@code SPRING_DATASOURCE_URL/USERNAME/PASSWORD}）指定。
 * 连接池交给 Spring Boot 的 {@code DataSourceAutoConfiguration} 建。
 *
 * <p>{@code --open} 用全放行策略，**只用于本地开发**。
 * 不加它时权限策略来自库里的 {@code cairn_access_policy}（默认全拒）。
 */
public final class Main {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || !"serve".equals(args[0])) {
            usage();
            System.exit(64);
        }
        int port = 8080;
        boolean open = false;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> {
                    if (i + 1 >= args.length) {
                        log.error("--port 缺参数");
                        System.exit(64);
                    }
                    port = Integer.parseInt(args[++i]);
                }
                case "--open" -> open = true;
                default -> {
                    log.error("未知参数：{}", args[i]);
                    System.exit(64);
                }
            }
        }

        var env = CairnConfig.environment();
        var props = CairnConfig.load(env);
        String dsUrl = env.getProperty("spring.datasource.url", "");
        if (dsUrl == null || dsUrl.isBlank()) {
            log.error("未配置 Cairn 库（spring.datasource.url / SPRING_DATASOURCE_URL）。"
                    + "模型、本体、策略、数据源注册表与审计都存放在这个库里。");
            System.exit(64);
        }

        // 启动前：建连接池、确保 schema 就绪、读取策略与本体。
        // 这些必须在 Spring 容器里才能统一管理 Bean；但策略/本体若不预读，
        // 查询侧会先以全拒启动再换，留下一个窗口。所以先在最前面读一次，
        // 同一套数据源随后注入给 Spring 上下文。
        var poolSettings = new DataSourceConfig.PoolSettings(
                env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class, 10),
                env.getProperty("spring.datasource.hikari.minimum-idle", Integer.class, 2),
                env.getProperty("spring.datasource.hikari.connection-timeout", Long.class, 10_000L),
                env.getProperty("spring.datasource.hikari.idle-timeout", Long.class, 600_000L),
                env.getProperty("spring.datasource.hikari.max-lifetime", Long.class, 1_800_000L));
        DataSource ds = HikariPooledDataSources.pooled("cairn",
                dsUrl,
                env.getProperty("spring.datasource.username", ""),
                env.getProperty("spring.datasource.password", ""),
                poolSettings);

        try {
            // 容器外预读：用 MyBatis-Plus 的 SqlSessionTemplate 装配 Mapper，
            // 与 Spring 上下文里的 MyBatis-Plus 自动配置共用同一套 Mapper/Entity。
            var sessionFactory = CairnDatabase.sessionFactory(ds);
            var session = new org.mybatis.spring.SqlSessionTemplate(sessionFactory);
            var modelMapper = session.getMapper(CairnModelMapper.class);
            var modelVersionMapper = session.getMapper(CairnModelVersionMapper.class);
            var modelReleaseMapper = session.getMapper(CairnModelReleaseMapper.class);
            SchemaInitializer.ensureSchema(ds);
            CairnSeed.ensureDefaultModel(modelMapper, modelVersionMapper);
            var ontologyMapper = session.getMapper(CairnOntologyMapper.class);
            var ontologyVersionMapper = session.getMapper(CairnOntologyVersionMapper.class);
            var activeOntology = CairnConfig.activeOntology(
                    ontologyMapper, ontologyVersionMapper, props);

            AccessPolicy policy;
            if (open) {
                policy = Policies.open();
                log.warn("--open 使用全放行策略，忽略库里的权限策略。仅适用于本地开发。");
            } else {
                try {
                    policy = CairnSeed.loadPolicy(
                            session.getMapper(CairnAccessPolicyMapper.class),
                            session.getMapper(CairnPolicyRuleMapper.class));
                } catch (Exception e) {
                    log.error("权限策略加载失败，回退到全拒：{}", e.getMessage());
                    policy = Policies.denyAll();
                }
                String desc = policy instanceof RuleBasedPolicy r
                        ? (r.rules().isEmpty() ? "未配置（全拒）" : r.rules().size() + " 条规则")
                        : policy.getClass().getSimpleName();
                log.info("权限策略：{}", desc);
            }

            SecretCipher cipher = LocalMasterKeyCipher.fromConfig(
                    props.secret().masterKey(), props.secret().masterKeyFile());
            var dsStore = new DataSourceService(
                    session.getMapper(CairnDataSourceMapper.class), props, cipher, null);
            DataSources storeSources = dataSourcesFromStore(dsStore);

            SqlDialect storeDialect = storeSources != null
                    ? dialectOfSources(storeSources, props.jdbcDialect())
                    : props.jdbcDialect();
            DataSources sources = storeSources != null ? storeSources : props.dataSources();
            QueryRunner runner = sources.isEmpty() ? null : new QueryRunner(sources);
            if (runner == null) {
                log.warn("未配置数据源（cairn.jdbc.url / CAIRN_JDBC_URL 或数据源注册表），"
                        + "/query 将返回 503，只能用 /compile。");
            }
            AutoCloseable bizPool = sources instanceof HikariPooledDataSources p ? p : null;

            var cfg = new CairnApplication.Config();
            // 注意：上面的预读用了独立的池（ds），这里把它作为业务库连接池之外
            // 的 Cairn 库连接传入。启动后 Spring 上下文不再另建池（由 Config 注入），
            // 由 Running.stop() 负责关闭。
            cfg.dataSource = ds;
            cfg.port = port;
            cfg.modelProvider = new StoreBackedProvider(modelMapper, modelVersionMapper);
            cfg.policy = policy;
            cfg.ontology = activeOntology.ontology();
            cfg.conceptCheckEnabled = activeOntology.enabled();
            cfg.policyEnforced = !open;
            cfg.runner = runner;
            cfg.poolToClose = bizPool;
            cfg.adminDialect = dialect(props, storeSources).name();
            cfg.queryDialect = storeDialect;
            cfg.iamEnabled = props.iam().enabled();
            if (storeSources != null && !storeSources.isEmpty()) {
                cfg.businessOpen = name -> {
                    try {
                        return storeSources.connect(name);
                    } catch (java.sql.SQLException e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                };
                cfg.businessDialect = name -> {
                    var c = storeSources.config(name);
                    return c == null ? props.jdbcDialect().name() : c.dialect().name();
                };
            }
            var server = CairnApplication.start(cfg);
            Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
        } catch (Exception e) {
            try {
                if (ds instanceof AutoCloseable closeable) {
                    closeable.close();
                }
            } catch (Exception ignored) {
                // 启动失败时关池失败不影响错误信息
            }
            throw e;
        }
    }

    private static DataSources dataSourcesFromStore(DataSourceService store) {
        try {
            var configs = store.toConfigs();
            if (configs.isEmpty()) {
                return null;
            }
            log.info("数据源来自注册表：{}",
                    configs.stream().map(DataSourceConfig::name).toList());
            return new HikariPooledDataSources(configs);
        } catch (Exception e) {
            log.warn("读数据源注册表失败，回落到环境变量：{}", e.getMessage());
            return null;
        }
    }

    private static SqlDialect dialect(CairnProperties props, DataSources storeSources) {
        return storeSources != null
                ? dialectOfSources(storeSources, props.jdbcDialect())
                : props.jdbcDialect();
    }

    private static SqlDialect dialectOfSources(DataSources sources, SqlDialect fallback) {
        java.util.Set<SqlDialect> dialects = new java.util.LinkedHashSet<>();
        for (String name : sources.names()) {
            var c = sources.config(name);
            if (c != null) {
                dialects.add(c.dialect());
            }
        }
        if (dialects.size() == 1) {
            return dialects.iterator().next();
        }
        if (dialects.size() > 1) {
            log.warn("注册表里的数据源方言不一致：{}。请求必须显式指定 dialect。", dialects);
        }
        return fallback;
    }

    private static void usage() {
        System.out.println("""
                cairn —— 只输出可证明正确的数字的语义层

                用法:
                  cairn serve [--port 8080] [--open]

                  --open   全放行策略（仅本地开发）。不加则使用库里的权限策略。

                认证（iam-platform，默认关闭）:
                  CAIRN_IAM_ENABLED=true 开启 Bearer 内省 + 浏览器登录（/bff/login）
                  IAM_BASE_URL           IAM 地址（默认 http://127.0.0.1:9000）
                  IAM_BFF_ID / IAM_BFF_SECRET        浏览器客户端（authorization_code + PKCE）
                  IAM_RESOURCE_ID / IAM_RESOURCE_SECRET  服务客户端（client_credentials）
                  IAM_BFF_REDIRECT_URI   回调地址（默认 http://127.0.0.1:18090/bff/callback）
                  REDIS_HOST / REDIS_PORT / REDIS_PASSWORD  会话与内省缓存

                配置（application.yml 与同名环境变量，环境变量优先）:
                  Cairn 库  spring.datasource.url / username / password
                            （SPRING_DATASOURCE_URL / USERNAME / PASSWORD）
                            模型、本体、策略、数据源注册表与审计都存在这个库里
                  主密钥    CAIRN_MASTER_KEY 或 CAIRN_MASTER_KEY_FILE
                            用于加密/解密数据源注册表里的密码
                  业务库    cairn.jdbc.*（CAIRN_JDBC_URL / USER / PASSWORD / DIALECT）
                            单通配数据源兜底；注册表里有数据源时优先用注册表
                  Cairn 库连接池 spring.datasource.hikari.*
                  业务库连接池默认值 cairn.pool.*
                """);
    }
}
