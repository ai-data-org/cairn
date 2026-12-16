package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;
import com.liusongbo.cairn.web.entity.CairnAccessPolicy;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * 权限策略的 MyBatis-Plus 持久化（替代原 {@code AccessPolicyStore}）。
 * 单行表 {@code cairn_access_policy}，id 固定为 1。
 *
 * <p>保存时先解析再写：存进去的一定能用。读取失败时抛异常，调用方回退到全拒。
 */
public class CairnPolicyRepository {

    private static final int SINGLETON_ID = 1;

    private final CairnAccessPolicyMapper mapper;

    public CairnPolicyRepository(CairnAccessPolicyMapper mapper) {
        this.mapper = mapper;
    }

    public record Doc(String doc, int rev, String updatedBy, Instant updatedAt) {
        public boolean isEmpty() {
            return doc == null || doc.isBlank();
        }
    }

    public boolean exists() {
        return mapper.selectById(SINGLETON_ID) != null;
    }

    /** 当前策略文档。从未配置过时返回空文档 + rev 0。 */
    public Doc current() {
        CairnAccessPolicy row = mapper.selectById(SINGLETON_ID);
        if (row == null) {
            return new Doc("", 0, null, null);
        }
        return new Doc(row.getDoc(), row.getRev() == null ? 0 : row.getRev(),
                row.getUpdatedBy(), row.getUpdatedAt());
    }

    /**
     * 加载并解析成策略。从未配置时返回全拒（{@link RuleBasedPolicy#empty()}）。
     *
     * @throws PolicyLoader.PolicyFormatException 库里的策略解析不了
     */
    public RuleBasedPolicy load() {
        Doc d = current();
        if (d.isEmpty()) {
            return RuleBasedPolicy.empty();
        }
        return PolicyLoader.load(d.doc(), "cairn_access_policy");
    }

    /**
     * 保存策略。先解析再写。
     *
     * @param expectedRev 客户端读到的 rev；不匹配抛 {@link OptimisticLockConflictException}
     * @return 新的 rev
     */
    @Transactional
    public int save(String doc, int expectedRev, String by) {
        PolicyLoader.load(doc, "提交的策略");
        Doc cur = current();
        if (cur.rev() != expectedRev) {
            throw new OptimisticLockConflictException(
                    "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev=" + cur.rev() + "）",
                    expectedRev, cur.rev());
        }
        int next = expectedRev + 1;
        Instant now = Instant.now();
        if (cur.isEmpty() && expectedRev == 0) {
            CairnAccessPolicy row = new CairnAccessPolicy();
            row.setId(SINGLETON_ID);
            row.setDoc(doc);
            row.setRev(next);
            row.setUpdatedBy(by);
            row.setUpdatedAt(now);
            mapper.insert(row);
        } else {
            int n = mapper.update(null, new LambdaUpdateWrapper<CairnAccessPolicy>()
                    .eq(CairnAccessPolicy::getId, SINGLETON_ID)
                    .eq(CairnAccessPolicy::getRev, expectedRev)
                    .set(CairnAccessPolicy::getDoc, doc)
                    .set(CairnAccessPolicy::getRev, next)
                    .set(CairnAccessPolicy::getUpdatedBy, by)
                    .set(CairnAccessPolicy::getUpdatedAt, now));
            if (n == 0) {
                throw new OptimisticLockConflictException(
                        "策略已被他人修改（期望 rev=" + expectedRev + "，实际 rev="
                                + current().rev() + "）",
                        expectedRev, current().rev());
            }
        }
        return next;
    }
}
