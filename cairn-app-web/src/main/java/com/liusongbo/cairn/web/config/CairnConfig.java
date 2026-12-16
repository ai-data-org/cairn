package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.Ontology;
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
 * <p>{@code Main}（web 与 mcp）在启动 Spring 上下文之前需要读配置
 * （起端口、业务库兜底数据源、本体等）。这里用 Spring Boot 自己的配置加载
 * 与绑定（{@link ConfigDataEnvironmentPostProcessor} + {@link Binder}），
 * 保证启动前读到的值与容器内 {@code @ConfigurationProperties} 读到的是同一套规则：
 * {@code application.yml} → 环境变量覆盖。
 *
 * <p>不再在这里打开配置库连接 —— 合库后 Cairn 库的 {@link javax.sql.DataSource}
 * 由 Spring Boot 的自动配置统一管理（{@code spring.datasource.*}）。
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
     * 库里有已发布版本，或配了 {@code cairn.ontology.file}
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
     * @param repository 本体存储。为 null 时只看文件
     */
    public static ActiveOntology activeOntology(CairnOntologyRepository repository,
                                               CairnProperties props) {
        if (repository != null) {
            try {
                // 选「最近发布」而不是「list() 第一个」——
                // 后者按名字排序，与运行时「发布即生效」的规则不一致。
                var summary = repository.latestPublished().orElse(null);
                if (summary != null) {
                    var pub = repository.published(summary.id()).orElseThrow();
                    var o = OntologyDocuments.toOntology(pub.getDoc());
                    log.info("本体从配置库加载：{} v{}（{} 个概念）",
                            summary.name(), pub.getVersionNo(), o.concepts().size());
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
            log.error("本体加载失败：{}。概念闭包展开**不启用**。", e.getMessage());
            return new ActiveOntology(Ontology.empty(), false);
        }
    }
}
