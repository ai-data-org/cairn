package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 策略试算用的规则策略、以及策略是否对查询生效（--open 时不生效）。 */
@Component
public class PolicyRuntime {

    private final CairnQueryService queryService;
    private volatile RuleBasedPolicy checkPolicy;
    private volatile boolean enforced;

    public PolicyRuntime(CairnQueryService queryService,
                         AccessPolicy policy,
                         @Value("${cairn.policy-enforced:true}") boolean enforced) {
        this.queryService = queryService;
        this.checkPolicy = policy instanceof RuleBasedPolicy rp ? rp : RuleBasedPolicy.empty();
        this.enforced = enforced;
    }

    public RuleBasedPolicy checkPolicy() {
        return checkPolicy;
    }

    public boolean enforced() {
        return enforced;
    }

    public void setEnforced(boolean enforced) {
        this.enforced = enforced;
    }

    /** 配置台保存策略：更新试算策略；若策略生效则同步到查询服务。 */
    public void applySaved(RuleBasedPolicy loaded) {
        this.checkPolicy = loaded == null ? RuleBasedPolicy.empty() : loaded;
        if (this.enforced) {
            queryService.swapPolicy(this.checkPolicy);
        }
    }

    /** 查询侧直接换策略（测试与启动注入）。 */
    public void swap(AccessPolicy policy) {
        AccessPolicy p = policy == null ? Policies.denyAll() : policy;
        if (p instanceof RuleBasedPolicy rp) {
            this.checkPolicy = rp;
        }
        queryService.swapPolicy(p);
    }
}
