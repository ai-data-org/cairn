package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.web.config.CairnConfig;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.entity.CairnOntologyVersion;
import com.liusongbo.cairn.web.mapper.CairnOntologyMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper;
import com.liusongbo.cairn.web.util.OntologyDocuments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 当前生效的本体与「概念校验是否启用」标记。发布后同步到查询服务。
 *
 * <p>多实例部署时，某个实例发布本体后，其他实例通过 {@link #refreshIfChanged()}
 * 定期按库里「最近发布」规则重新选出生效本体并热替换。
 */
@Component
public class OntologyRuntime {

    private static final Logger log = LoggerFactory.getLogger(OntologyRuntime.class);

    private final CairnQueryService queryService;
    private final CairnOntologyMapper ontologies;
    private final CairnOntologyVersionMapper versions;
    private final CairnProperties props;
    /** 最近一次应用/注入的生效版本标记；null 表示未绑定本体库。 */
    private volatile String appliedKey;
    /** 最近一次同步时库里的生效本体版本键（坏版本也会记下来，避免每个请求重复解析）。 */
    private volatile String seenKey;
    private volatile boolean seenKnown;
    private volatile boolean appliedKnown;
    private volatile Ontology active;
    private volatile boolean conceptCheckEnabled;

    @Autowired
    public OntologyRuntime(CairnQueryService queryService,
                           Ontology ontology,
                           @Value("${cairn.concept-check-enabled:false}") boolean conceptCheckEnabled,
                           ObjectProvider<CairnOntologyMapper> ontologies,
                           ObjectProvider<CairnOntologyVersionMapper> versions,
                           ObjectProvider<CairnProperties> props) {
        this(queryService, ontology, conceptCheckEnabled,
                ontologies == null ? (CairnOntologyMapper) null : ontologies.getIfAvailable(),
                versions == null ? (CairnOntologyVersionMapper) null : versions.getIfAvailable(),
                props == null ? (CairnProperties) null : props.getIfAvailable());
    }

    /** 测试/嵌入用构造：不绑定本体库，{@link #refreshIfChanged()} 永远返回 false。 */
    public OntologyRuntime(CairnQueryService queryService, Ontology ontology,
                           boolean conceptCheckEnabled) {
        this(queryService, ontology, conceptCheckEnabled,
                (CairnOntologyMapper) null, (CairnOntologyVersionMapper) null,
                (CairnProperties) null);
    }

    private OntologyRuntime(CairnQueryService queryService, Ontology ontology,
                            boolean conceptCheckEnabled,
                            CairnOntologyMapper ontologies,
                            CairnOntologyVersionMapper versions,
                            CairnProperties props) {
        this.queryService = queryService;
        this.ontologies = ontologies;
        this.versions = versions;
        this.props = props;
        this.active = ontology == null ? Ontology.empty() : ontology;
        this.conceptCheckEnabled = conceptCheckEnabled;
        // 不预设 appliedKey/seenKey：首次同步时从库里读一次（与启动注入一致的话只解析一次），
        // 这样嵌入方即使注入了空本体，也能同步到库里已有的已发布本体。
        this.appliedKey = null;
        this.appliedKnown = false;
        this.seenKey = null;
        this.seenKnown = false;
    }

    public Ontology active() {
        return active;
    }

    public boolean conceptCheckEnabled() {
        return conceptCheckEnabled;
    }

    /** 只更新配置台侧状态，不切换查询服务（供启动注入与测试使用）。 */
    public void setActive(Ontology o) {
        setActive(o, false);
    }

    public void setActive(Ontology o, boolean published) {
        this.active = o == null ? Ontology.empty() : o;
        this.conceptCheckEnabled = published;
    }

    /** 发布本体：更新状态并立即让查询侧使用新本体。 */
    public void activatePublished(Ontology o) {
        setActive(o, true);
        queryService.swapOntology(this.active);
        String key = keyOf(currentPublishedKey());
        this.appliedKey = key;
        this.appliedKnown = true;
        this.seenKey = key;
        this.seenKnown = key != null;
    }

    /**
     * 多实例同步用：若库里当前生效的本体（最近发布的版本）与本实例已应用的不同，则热替换。
     *
     * <p>库里没有已发布本体且未配置本体文件时回落为空本体（不启用概念校验）；
     * 初始由本体文件提供的实例不会被同步清掉（只在库里确实有生效版本时才替换）。
     */
    public synchronized boolean refreshIfChanged() {
        if (ontologies == null || versions == null) {
            return false;
        }
        CairnOntologyVersion pub;
        try {
            var latest = CairnConfig.latestPublished(ontologies, versions);
            pub = latest == null ? null : versions.selectPublishedByOntologyId(latest.getId());
        } catch (RuntimeException e) {
            log.warn("读取已发布本体失败，保持当前本体：{}", e.getMessage());
            return false;
        }
        String key = pub == null ? null : keyOf(pub);
        if (pub == null) {
            // 库里没有已发布本体：保持当前（启动注入/本体文件/空）不动。
            // 生效中的本体不允许删除，所以正常流程里不会出现「从有变无」。
            this.seenKey = null;
            this.seenKnown = true;
            return false;
        }
        if (key != null && key.equals(seenKey)) {
            return false;
        }
        this.seenKey = key;
        Ontology parsed;
        try {
            parsed = OntologyDocuments.validate(pub.getDoc());
        } catch (RuntimeException e) {
            log.error("已发布本体版本 id={} 无法解析，保持当前本体：{}", pub.getId(), e.getMessage());
            // seenKey 已记住这个坏版本，避免每个请求都重复解析与刷日志；发布新版本后会重试
            return false;
        }
        setActive(parsed, true);
        queryService.swapOntology(this.active);
        this.appliedKey = key;
        this.appliedKnown = true;
        this.seenKey = key;
        this.seenKnown = true;
        log.info("生效本体已同步：v{}（{} 个概念）", pub.getVersionNo(), parsed.concepts().size());
        return true;
    }

    private CairnOntologyVersion currentPublishedKey() {
        if (ontologies == null || versions == null) {
            return null;
        }
        try {
            var latest = CairnConfig.latestPublished(ontologies, versions);
            return latest == null ? null : versions.selectPublishedByOntologyId(latest.getId());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String keyOf(CairnOntologyVersion v) {
        return v == null ? null : v.getId() + "@" + v.getRev() + "@" + Objects.toString(v.getPublishedAt(), "");
    }

    /** 当前已应用的本体版本 id（测试用；null 表示无库内生效本体）。 */
    public String appliedKey() {
        return appliedKey;
    }
}
