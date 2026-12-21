package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.dto.PolicyReorderRequest;
import com.liusongbo.cairn.web.dto.PolicyRuleSaveRequest;
import com.liusongbo.cairn.web.dto.SavePolicyRequest;
import com.liusongbo.cairn.web.http.RequestValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("策略服务")
class PolicyServiceTest {

    private static final String POLICY = """
            default: deny
            rules:
              - name: analysts
                effect: allow
                roles: [analyst]
                dataset: orders
                metrics: [revenue]
            """;

    private PolicyService service;

    @BeforeEach
    void setUp() throws Exception {
        DataSource ds = TestDataSources.h2("policysvc");
        TestDb.initSchema(ds);
        service = ServiceTestSupport.wiring(ds).policyService();
    }

    @Test
    @DisplayName("初始未配置：空文档 rev 0")
    void initiallyEmpty() {
        var out = service.getPolicy();
        assertThat(out.get("configured")).isEqualTo(false);
        assertThat(out.get("rev")).isEqualTo(0);
    }

    @Test
    @DisplayName("保存后 rev 递增，可读取和解析")
    void saveAndReload() {
        var out = service.savePolicy(new SavePolicyRequest(POLICY, 0, "ops"));
        assertThat(out.get("rev")).isEqualTo(1);
        assertThat(out.get("ruleCount")).isEqualTo(1);
        assertThat(service.getPolicy().get("configured")).isEqualTo(true);
    }

    @Test
    @DisplayName("rev 不匹配返回 409 conflict")
    void optimisticLock() {
        service.savePolicy(new SavePolicyRequest(POLICY, 0, "ops"));
        assertThatThrownBy(() -> service.savePolicy(new SavePolicyRequest(POLICY, 0, "other")))
                .isInstanceOf(RequestValidationException.class)
                .hasMessageContaining("rev");
    }

    @Test
    @DisplayName("非法策略拒绝且不写库")
    void invalidRejected() {
        assertThatThrownBy(() -> service.savePolicy(
                new SavePolicyRequest("rules:\n  - effect: allow\n", 0, "ops")))
                .isInstanceOf(RequestValidationException.class);
        assertThat(service.getPolicy().get("configured")).isEqualTo(false);
    }

    @Test
    @DisplayName("规则拆表：整份保存后落成规则行，带 id 与 position")
    void rulesStoredAsRows() {
        service.savePolicy(new SavePolicyRequest(POLICY, 0, "ops"));

        var list = service.listRules();
        @SuppressWarnings("unchecked")
        var rules = (java.util.List<java.util.Map<String, Object>>) list.get("rules");
        assertThat(rules).hasSize(1);
        assertThat(rules.get(0).get("name")).isEqualTo("analysts");
        assertThat(rules.get(0).get("id")).isNotNull();
        assertThat(rules.get(0).get("position")).isEqualTo(1000);
        assertThat(list.get("rev")).isEqualTo(1);
    }

    @Test
    @DisplayName("单条规则：新增、修改、重排、删除，每次推进 rev")
    void ruleCrud() {
        service.savePolicy(new SavePolicyRequest(POLICY, 0, "ops"));

        var created = service.createRule(new PolicyRuleSaveRequest(
                "second", java.util.List.of("viewer"), null, "customers", "allow",
                null, null, 1, "ops"));
        assertThat(created.get("rev")).isEqualTo(2);
        assertThat(created.get("ruleCount")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        var createdRule = (java.util.Map<String, Object>) created.get("rule");
        long id = ((Number) createdRule.get("id")).longValue();

        var updated = service.updateRule(id, new PolicyRuleSaveRequest(
                "second-renamed", java.util.List.of("viewer"), null, "customers", "deny",
                null, null, 2, "ops"));
        assertThat(updated.get("rev")).isEqualTo(3);

        var list = service.listRules();
        @SuppressWarnings("unchecked")
        var rules = (java.util.List<java.util.Map<String, Object>>) list.get("rules");
        var ids = rules.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        // 把新规则放到最前
        var reorderedIds = new java.util.ArrayList<Long>();
        reorderedIds.add(id);
        ids.stream().filter(x -> x != id).forEach(reorderedIds::add);
        var reordered = service.reorderRules(new PolicyReorderRequest(reorderedIds, 3, "ops"));
        assertThat(reordered.get("rev")).isEqualTo(4);
        @SuppressWarnings("unchecked")
        var afterReorder = (java.util.List<java.util.Map<String, Object>>) service.listRules().get("rules");
        assertThat(afterReorder.get(0).get("name")).isEqualTo("second-renamed");

        var deleted = service.deleteRule(id, 4, "ops");
        assertThat(deleted.get("rev")).isEqualTo(5);
        assertThat(deleted.get("ruleCount")).isEqualTo(1);
    }

    @Test
    @DisplayName("单条规则 rev 不匹配返回冲突")
    void ruleConflict() {
        service.savePolicy(new SavePolicyRequest(POLICY, 0, "ops"));
        assertThatThrownBy(() -> service.createRule(new PolicyRuleSaveRequest(
                "x", java.util.List.of(), null, "orders", "allow",
                null, null, 0, "ops")))
                .isInstanceOf(com.liusongbo.cairn.web.http.OptimisticLockConflictException.class);
    }

    @Test
    @DisplayName("老库只有 doc 时首次读取会迁移到规则表（幂等）")
    void legacyDocMigrated() {
        DataSource ds = TestDataSources.h2("policysvcmig");
        TestDb.initSchema(ds);
        var metaMapper = TestDb.mapper(ds,
                com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper.class);
        var ruleMapper = TestDb.mapper(ds,
                com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper.class);
        var row = new com.liusongbo.cairn.web.entity.CairnAccessPolicy();
        row.setId(1);
        row.setDoc(POLICY);
        row.setRev(1);
        row.setUpdatedBy("legacy");
        row.setUpdatedAt(java.time.Instant.now());
        metaMapper.insert(row);
        assertThat(ruleMapper.selectCount(null)).isZero();

        var policy = com.liusongbo.cairn.web.util.PolicyStore.load(metaMapper, ruleMapper);

        assertThat(policy.rules()).hasSize(1);
        assertThat(ruleMapper.selectCount(null)).isEqualTo(1);
        // 再调一次不会重复插入
        com.liusongbo.cairn.web.util.PolicyStore.load(metaMapper, ruleMapper);
        assertThat(ruleMapper.selectCount(null)).isEqualTo(1);
    }
}
