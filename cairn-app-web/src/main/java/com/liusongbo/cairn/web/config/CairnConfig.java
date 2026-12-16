package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Path;

/**
 * 在 Spring 容器启动之前读取 {@code application.yml} + 环境变量。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>{@code Main}（web 与 mcp）需要在启动 Spring 上下文之前造出连接池、
 * 配置库连接、本体等对象（连不上配置库要退出、池要在服务停止时关闭）。
 * 这里用 Spring Boot 自己的配置加载与绑定（{@link ConfigDataEnvironmentPostProcessor}
 * + {@link Binder}），保证启动前读到的值与容器内 {@code @ConfigurationProperties}
 * 读到的是同一套规则：{@code application.yml} → 环境变量覆盖。
 *
 * <p>本类只负责「读配置」与「从配置造基础对象」，不是第二个 RuntimeConfig：
 * 所有可配置项都在 {@link CairnProperties} 与 {@code application.yml} 里。
 */
public final class CairnConfig {

    private static final Logger log = LoggerFactory.getLogger(CairnConfig.class);

    private CairnConfig() {
    }

    /**
     * 新建一个已加载配置文件与环境变量的环境。
     *
     * <p>{@link ConfigDataEnvironmentPostProcessor#applyTo} 会按 Spring Boot
     * 标准位置查找 {@code application.yml}（{@code ./config/}、{@code ./}、
     * {@code classpath:/config/}、{@code classpath:/}）并处理 profile。
     */
    public static ConfigurableEnvironment environment() {
        var env = new StandardEnvironment();
        ConfigurationPropertySources.attach(env);
        ConfigDataEnvironmentPostProcessor.applyTo(env);
        ConfigurationPropertySources.attach(env);
        return env;
    }

    /** 读取 {@code cairn.*} 配置。 */
    public static CairnProperties load() {
        return load(environment());
    }

    /** 从给定环境绑定 {@code cairn.*} 配置。 */
    public static CairnProperties load(ConfigurableEnvironment env) {
        ConfigurationPropertySources.attach(env);
        return Binder.get(env).bindOrCreate("cairn", CairnProperties.class);
    }

    // ────────────────────────────────────────────────────────
    // 本体
    // ────────────────────────────────────────────────────────

    /**
     * 生效的本体，以及**本体能力是否启用**。
     *
     * <p>启用意味着：模型里声明的概念会被校验。来源有两处 ——
     * 配置库里存在已发布版本，或配了 {@code cairn.ontology.file}
     * （环境变量 {@code CAIRN_ONTOLOGY_FILE}）。两者都没有就是「没用本体」，
     * 此时模型声明概念也不报错。
     */
    public record ActiveOntology(Ontology ontology, boolean enabled) {
    }

    /**
     * 取生效本体：**先库后文件**。
     *
     * <p>库里有已发布版本时用库里的（配置台能改）；没有才回落到文件
     * （兼容旧部署）。两者都没有就是空本体 —— 闭包展开不启用。
     *
     * <p>顺序不能反：文件优先的话，配置台里改了本体但不生效，
     * 而用户以为生效了。
     *
     * @param store 配置库。为 null 时只看文件
     */
    public static ActiveOntology activeOntology(ModelStore store, CairnProperties props) {
        if (store != null) {
            try {
                var os = new OntologyStore(store.connection());
                // 选「最近发布」而不是「list() 第一个」。
                // 后者按名字排序，与运行时「发布即生效」的规则不一致 ——
                // 表现是重启前后生效的本体变了，而用户看不出为什么。
                // 详见 OntologyStore.latestPublished 的注释。
                var summary = os.latestPublished().orElse(null);
                if (summary != null) {
                    var pub = os.published(summary.id()).orElseThrow();
                    var o = OntologyStore.toOntology(pub.doc());
                    log.info("本体从配置库加载：{} v{}（{} 个概念）",
                            summary.name(), pub.versionNo(), o.concepts().size());
                    // 已发布版本存在 → 启用，即使它一个概念都没有
                    return new ActiveOntology(o, true);
                }
                log.info("配置库里没有已发布的本体，回落到文件");
            } catch (Exception e) {
                log.warn("读取配置库本体失败：{}，回落到文件", e.getMessage());
            }
        }
        return activeOntologyFromFile(props);
    }

    /**
     * 从 {@code cairn.ontology.file} 加载本体，并报告是否启用。
     *
     * <p>配了文件就算启用 —— 即便文件里没有概念。
     */
    public static ActiveOntology activeOntologyFromFile(CairnProperties props) {
        String path = props.ontology().file();
        if (path == null) {
            log.info("未配置本体（cairn.ontology.file），概念闭包展开不启用");
            return new ActiveOntology(Ontology.empty(), false);
        }
        try {
            var o = Ontology.load(Path.of(path));
            log.info("本体已加载：{}（{} 个概念，其中 {} 个有子类型）",
                    o.name(), o.concepts().size(), o.conceptsWithChildren());
            return new ActiveOntology(o, true);
        } catch (Exception e) {
            // 本体加载失败**不阻止启动** —— 但要说清楚「展开没生效」。
            // 静默降级成空本体会让用户以为筛选含子类型了，而实际没有。
            log.error("本体加载失败：{}。概念闭包展开**不启用**。", e.getMessage());
            return new ActiveOntology(Ontology.empty(), false);
        }
    }

    // ────────────────────────────────────────────────────────
    // 配置库
    // ────────────────────────────────────────────────────────

    /**
     * 打开配置库（{@code cairn.store.jdbc.url} / {@code CAIRN_STORE_JDBC_URL}）。
     * 没配返回 null。
     *
     * <p>返回的 {@link ModelStore} 持有连接，调用方负责关闭。
     */
    public static ModelStore openStore(CairnProperties.Store store) throws java.sql.SQLException {
        CairnProperties.Jdbc jdbc = store == null ? null : store.jdbc();
        if (jdbc == null || !jdbc.configured()) {
            return null;
        }
        var conn = java.sql.DriverManager.getConnection(jdbc.url(), jdbc.user(), jdbc.password());
        var modelStore = new ModelStore(conn);
        try {
            modelStore.ensureSchema();
        } catch (java.io.IOException e) {
            throw new java.sql.SQLException("建配置表失败：" + e.getMessage(), e);
        }
        return modelStore;
    }

    /** 模型来源：库里有已发布版本就用库，否则用文件。 */
    public static ModelProvider modelProvider(ModelStore store, Path modelFile)
            throws java.io.IOException {
        if (store != null) {
            return new StoreBackedProvider(store);
        }
        return ModelProvider.of(OssieLoader.load(modelFile));
    }
}
