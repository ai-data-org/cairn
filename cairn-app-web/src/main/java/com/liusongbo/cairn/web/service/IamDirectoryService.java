package com.liusongbo.cairn.web.service;

import com.liusongboyy.iam.client.IamRoleDirectoryClient;
import com.liusongboyy.iam.client.IamUserDirectoryClient;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.http.RequestValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * IAM 角色 / 用户目录（阶段 4）：策略编辑器与用户选择器的数据来源。
 *
 * <h2>为什么由 Cairn 代理而不让浏览器直连 IAM</h2>
 *
 * <p>读目录要服务客户端凭证（scope {@code iam.principal}），凭证只在 Cairn
 * 服务端；浏览器也拿不到 IAM 的地址。Cairn 用已认证的会话/令牌 + 功能权限
 * {@code cairn.action.policy.edit} 把关后转发。
 *
 * <h2>IAM 未启用 / 凭据缺失 / 不可用</h2>
 *
 * <ul>
 *   <li>未启用或没配服务客户端密钥 → 返回 {@code {enabled:false}}（200）：
 *       这是配置状态，不是故障。前端据此回退为纯文本输入。</li>
 *   <li>启用了但 IAM 失败 → 503 {@code iam_unavailable}：不返回空列表冒充
 *       「没有角色」——空列表会让用户以为目录是空的而手工拼角色码。</li>
 * </ul>
 *
 * <h2>角色目录带短 TTL 缓存</h2>
 *
 * <p>角色目录变化很少，而策略编辑器每次打开都会拉一遍。缓存 60 秒；
 * 用户搜索不缓存（关键词组合多、也允许看到刚建的用户）。
 */
@Service
public class IamDirectoryService {

    private static final Logger log = LoggerFactory.getLogger(IamDirectoryService.class);

    /** 角色目录缓存 TTL。 */
    static final long ROLES_TTL_MS = 60_000L;

    /** 用户搜索条数上限（服务端会再夹一次）。 */
    static final int MAX_USER_LIMIT = 50;
    static final int DEFAULT_USER_LIMIT = 20;

    private final CairnProperties props;
    private final IamRoleDirectoryClient roleClient;
    private final IamUserDirectoryClient userClient;

    private volatile List<IamRoleDirectoryClient.RoleEntry> cachedRoles;
    private volatile long rolesExpireAt;

    public IamDirectoryService(CairnProperties props) {
        this.props = props;
        var iam = props.iam();
        if (iam.enabled() && iam.serviceClientSecret() != null
                && !iam.serviceClientSecret().isBlank()) {
            this.roleClient = new IamRoleDirectoryClient(
                    iam.baseUrl(), iam.serviceClientId(), iam.serviceClientSecret());
            this.userClient = new IamUserDirectoryClient(
                    iam.baseUrl(), iam.serviceClientId(), iam.serviceClientSecret());
        } else {
            this.roleClient = null;
            this.userClient = null;
        }
    }

    /** 目录是否可用（IAM 开启且配置了服务客户端）。 */
    public boolean enabled() {
        return roleClient != null;
    }

    /** 角色目录。IAM 不可用时抛 503。 */
    public Map<String, Object> roles() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!enabled()) {
            out.put("enabled", false);
            out.put("roles", List.of());
            return out;
        }
        List<IamRoleDirectoryClient.RoleEntry> entries = cachedRoles();
        List<Map<String, Object>> roles = new ArrayList<>(entries.size());
        for (var e : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", e.code());
            m.put("name", e.name());
            m.put("category", e.category());
            m.put("enabled", e.enabled());
            roles.add(m);
        }
        out.put("enabled", true);
        out.put("roles", roles);
        return out;
    }

    /** 按关键词搜索用户。IAM 不可用时抛 503。 */
    public Map<String, Object> users(String keyword, Integer limitParam) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!enabled()) {
            out.put("enabled", false);
            out.put("users", List.of());
            return out;
        }
        int limit = limitParam == null ? DEFAULT_USER_LIMIT
                : Math.max(1, Math.min(MAX_USER_LIMIT, limitParam));
        String kw = keyword == null ? "" : keyword.trim();
        List<IamUserDirectoryClient.UserEntry> entries;
        try {
            entries = userClient.users(kw, limit);
        } catch (RuntimeException e) {
            log.warn("读取 IAM 用户目录失败：{}", e.getMessage());
            throw new RequestValidationException(503, "iam_unavailable",
                    "IAM 用户目录暂不可用，请稍后重试或手工输入用户名");
        }
        List<Map<String, Object>> users = new ArrayList<>(entries.size());
        for (var e : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("username", e.username());
            m.put("displayName", e.displayName());
            m.put("status", e.status());
            users.add(m);
        }
        out.put("enabled", true);
        out.put("users", users);
        return out;
    }

    private List<IamRoleDirectoryClient.RoleEntry> cachedRoles() {
        long now = System.currentTimeMillis();
        List<IamRoleDirectoryClient.RoleEntry> cached = cachedRoles;
        if (cached != null && now < rolesExpireAt) {
            return cached;
        }
        synchronized (this) {
            if (cachedRoles != null && System.currentTimeMillis() < rolesExpireAt) {
                return cachedRoles;
            }
            try {
                List<IamRoleDirectoryClient.RoleEntry> fresh = roleClient.roles();
                cachedRoles = fresh;
                rolesExpireAt = System.currentTimeMillis() + ROLES_TTL_MS;
                return fresh;
            } catch (RuntimeException e) {
                log.warn("读取 IAM 角色目录失败：{}", e.getMessage());
                throw new RequestValidationException(503, "iam_unavailable",
                        "IAM 角色目录暂不可用，请稍后重试或手工输入角色码");
            }
        }
    }

    /** 清缓存（测试用）。 */
    public void clearCache() {
        cachedRoles = null;
        rolesExpireAt = 0;
    }
}
