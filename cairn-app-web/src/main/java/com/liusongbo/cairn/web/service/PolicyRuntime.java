package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.web.util.PolicyStore;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 策略试算用的规则策略、以及策略是否对查询生效（--open 时不生效）。
 *
 * <p>多实例部署时，配置台在某一个实例保存策略后，其他实例通过 {@link #refreshIfChanged()}
 * 定期比较库里的策略 rev 并热替换（fail-closed：库里策略损坏或读不出来时换全拒，不保留旧策略）。
 */
@Component
public class PolicyRuntime {

    private static final Logger log = LoggerFactory.getLogger(PolicyRuntime.class);

    private final CairnQueryService queryService;
    private final CairnAccessPolicyMapper accessPolicies;
    private final CairnPolicyRuleMapper policyRules;
    /** 最近一次应用（或启动注入）的策略 rev；null 表示未绑定库（测试/嵌入）。 */
    private volatile Integer appliedRev;
    /** 最近一次同步时库里的策略 rev（即使未生效也记录，避免重复读取/重复刷日志）。 */
    private volatile Integer seenRev;
    private volatile RuleBasedPolicy checkPolicy;
    private volatile boolean enforced;

    @org.springframework.beans.factory.annotation.Autowired
    public PolicyRuntime(CairnQueryService queryService,
                         AccessPolicy policy,
                         @Value("${cairn.policy-enforced:true}") boolean enforced,
                         ObjectProvider<CairnAccessPolicyMapper> accessPolicies,
                         ObjectProvider<CairnPolicyRuleMapper> policyRules) {
        this(queryService, policy, enforced,
                accessPolicies == null ? (CairnAccessPolicyMapper) null : accessPolicies.getIfAvailable(),
                policyRules == null ? (CairnPolicyRuleMapper) null : policyRules.getIfAvailable());
    }

    /** 测试/嵌入用构造：不绑定策略库，{@link #refreshIfChanged()} 永远返回空。 */
    public PolicyRuntime(CairnQueryService queryService, AccessPolicy policy, boolean enforced) {
        this(queryService, policy, enforced, (CairnAccessPolicyMapper) null,
                (CairnPolicyRuleMapper) null);
    }

    private PolicyRuntime(CairnQueryService queryService, AccessPolicy policy,
                          boolean enforced, CairnAccessPolicyMapper accessPolicies,
                          CairnPolicyRuleMapper policyRules) {
        this.queryService = queryService;
        this.accessPolicies = accessPolicies;
        this.policyRules = policyRules;
        this.checkPolicy = policy instanceof RuleBasedPolicy rp ? rp : RuleBasedPolicy.empty();
        this.enforced = enforced;
        // 启动注入的策略视为与库里当前 rev 同步（Main 启动前刚从库里读的）
        Integer rev = currentRev();
        this.appliedRev = rev;
        this.seenRev = rev;
    }

    private Integer currentRev() {
        if (accessPolicies == null || policyRules == null) {
            return null;
        }
        try {
            return PolicyStore.currentMeta(accessPolicies).rev();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 多实例同步用：若库里的策略 rev 与本实例已应用的版本不同，则重新编译并替换。
     *
     * <p>fail-closed：库里的策略读不出来/解析失败时，查询侧换成**全拒**（不是保留旧策略），
     * 并记录告警；下一次同步成功后再恢复。{@code --open}（enforced=false）时不改查询策略，
     * 只更新试算策略。
     *
     * @return 本次是否实际应用了新策略
     */
    public synchronized boolean refreshIfChanged() {
        if (accessPolicies == null || policyRules == null) {
            return false;
        }
        int rev;
        try {
            rev = PolicyStore.currentMeta(accessPolicies).rev();
        } catch (RuntimeException e) {
            log.warn("读取策略 rev 失败，保持当前策略：{}", e.getMessage());
            return false;
        }
        if (appliedRev == null) {
            // 首次拿到库里的 rev（如启动时表还没建好）：把它当成基线，不覆盖调用方
            // 注入的策略（测试/嵌入的 Config.policy 或 --open）。
            this.appliedRev = rev;
            this.seenRev = rev;
            return false;
        }
        if (seenRev != null && seenRev == rev) {
            return false;
        }
        RuleBasedPolicy loaded;
        try {
            loaded = PolicyStore.load(accessPolicies, policyRules);
        } catch (PolicyLoader.PolicyFormatException e) {
            // 策略内容坏了：记为已看到这个 rev（避免每个请求重复解析刷日志），
            // 查询侧切全拒（fail-closed），不保留旧的（可能更宽松的）策略。
            log.error("库里的策略 rev={} 解析失败，查询侧切换为全拒（fail-closed）：{}",
                    rev, e.getMessage());
            this.seenRev = rev;
            this.checkPolicy = RuleBasedPolicy.empty();
            if (this.enforced) {
                queryService.swapPolicy(Policies.denyAll());
            }
            this.appliedRev = rev;
            return true;
        } catch (RuntimeException e) {
            // 读库的瞬时错误：同样 fail-closed 为全拒，但不记 seenRev，下次同步重试恢复。
            log.warn("读取策略 rev={} 失败，查询侧暂切全拒（fail-closed），下次同步重试：{}",
                    rev, e.getMessage());
            this.checkPolicy = RuleBasedPolicy.empty();
            if (this.enforced) {
                queryService.swapPolicy(Policies.denyAll());
            }
            return true;
        }
        this.seenRev = rev;
        this.checkPolicy = loaded;
        if (this.enforced) {
            queryService.swapPolicy(loaded);
        }
        this.appliedRev = rev;
        log.info("权限策略已同步到 rev={}（{} 条规则）", rev, loaded.rules().size());
        return true;
    }

    /** 当前已应用的策略 rev（测试用）。 */
    public Integer appliedRev() {
        return appliedRev;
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
        Integer rev = currentRev();
        if (rev != null) {
            this.appliedRev = rev;
            this.seenRev = rev;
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
