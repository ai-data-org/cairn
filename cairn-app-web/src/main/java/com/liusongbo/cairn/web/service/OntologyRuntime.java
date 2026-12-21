package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.ontology.Ontology;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 当前生效的本体与「概念校验是否启用」标记。发布后同步到查询服务。 */
@Component
public class OntologyRuntime {

    private final CairnQueryService queryService;
    private volatile Ontology active;
    private volatile boolean conceptCheckEnabled;

    public OntologyRuntime(CairnQueryService queryService,
                           Ontology ontology,
                           @Value("${cairn.concept-check-enabled:false}") boolean conceptCheckEnabled) {
        this.queryService = queryService;
        this.active = ontology == null ? Ontology.empty() : ontology;
        this.conceptCheckEnabled = conceptCheckEnabled;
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
    }
}
