package com.liusongbo.cairn.web.security;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Cairn 配置台的功能权限清单：**权限码的事实来源**。
 *
 * <h2>为什么清单在 Cairn 这边，而不是 IAM</h2>
 *
 * <p>权限码是代码的一部分——{@code @PreAuthorize("@perm.has('cairn.action.policy.edit')")}
 * 写在控制器上，那个字符串就是事实。由 IAM 维护必然漂移：IAM 里少打一个字母，
 * 权限永远不生效，而症状只是「按钮点了 403」，没人会想到去查 IAM 里的拼写。
 *
 * <p>所以本清单在启动时上报给 IAM（见 {@link CairnPermissionReporter}），
 * 新码进「待审核」，管理员确认后才能分配给角色。<b>改权限清单只改这个文件，
 * IAM 不用发版。</b>
 *
 * <h2>与前端的关系</h2>
 *
 * <p>前端 {@code cairn-console/src/permissions.ts} 里有同样的码。两份都是编译期
 * 的重复，不是运行时耦合；由 {@code CairnPermissionCatalogTest} 扫描两侧兜住
 * （前端多一个 / 少一个都会红）。
 *
 * <h2>与导航的关系</h2>
 *
 * <p>每个页面权限对应左侧导航的一项。导航清单 {@link #NAV} 与权限一起上报给 IAM，
 * 路径带 {@code /console/} 前缀（IAM 渲染成 {@code <a href>}，不知道本应用的 base）。
 */
public final class CairnPermissions {

    // ── 模块节点（不可勾选，只做分组，与 App.vue 的 NAV_GROUPS 对应）──
    public static final String MODULE_SEMANTIC = "cairn.semantic";
    public static final String MODULE_GOVERNANCE = "cairn.governance";

    // ── 语义层 ──
    public static final String PAGE_MODELS = "cairn.page.models";
    public static final String PAGE_ONTOLOGIES = "cairn.page.ontologies";
    public static final String PAGE_LINEAGE = "cairn.page.lineage";
    public static final String PAGE_TRY = "cairn.page.try";

    /** 新建 / 编辑 / 发布模型与版本、概念归属。 */
    public static final String ACTION_MODEL_EDIT = "cairn.action.model.edit";
    /** 删除模型不可逆，单独一个码。 */
    public static final String ACTION_MODEL_DELETE = "cairn.action.model.delete";
    /** 新建 / 编辑 / 发布本体。 */
    public static final String ACTION_ONTOLOGY_EDIT = "cairn.action.ontology.edit";
    /** 删除本体不可逆，单独一个码。 */
    public static final String ACTION_ONTOLOGY_DELETE = "cairn.action.ontology.delete";

    // ── 治理 ──
    public static final String PAGE_POLICY = "cairn.page.policy";
    public static final String PAGE_AUDIT = "cairn.page.audit";
    public static final String PAGE_GOVERNANCE = "cairn.page.governance";
    public static final String PAGE_DATASOURCES = "cairn.page.datasources";

    /**
     * 编辑权限策略（规则增删改、排序、整份 YAML）。
     * 策略决定谁能查什么，误授等于把数据访问权交出去，标记为敏感。
     */
    public static final String ACTION_POLICY_EDIT = "cairn.action.policy.edit";
    /** 编辑责任人 / 发表评论。 */
    public static final String ACTION_GOVERNANCE_EDIT = "cairn.action.governance.edit";
    /** 立即体检：会扫描全部已发布模型并落体检快照。 */
    public static final String ACTION_HEALTH_RUN = "cairn.action.health.run";
    /** 登记 / 编辑 / 删除数据源（含连接串与密码）。 */
    public static final String ACTION_DATASOURCE_MANAGE = "cairn.action.datasource.manage";
    /**
     * 测试连接。**单独一个码**：它会真的去连一个受控库，等于一次受限的探测能力
     * （能探内网端口是否可达）。
     */
    public static final String ACTION_DATASOURCE_TEST = "cairn.action.datasource.test";

    /** 节点类型。与 IAM 的 {@code PermissionKind} 一一对应。 */
    public enum Kind {
        MODULE,
        PAGE,
        ACTION
    }

    /**
     * 上报给 IAM 的一项。
     *
     * <p>{@code parent} 显式给，不从 code 推导：某天出现一个不规整的码时，
     * 推导会让权限树显示错乱——而错乱不报错。
     *
     * @param sensitive 是否是「等于部分超管能力」的码。配置界面要单独提示
     */
    public record Item(String code, String label, Kind kind, String parent, boolean sensitive) {
        public Item(String code, String label, Kind kind, String parent) {
            this(code, label, kind, parent, false);
        }
    }

    /**
     * 一个导航项。
     *
     * @param permission    单个码。与 {@code anyPermission} 二选一
     * @param anyPermission 任一即可
     */
    public record NavEntry(String label, String path, String permission,
                           List<String> anyPermission) {
        public NavEntry {
            anyPermission = anyPermission == null ? List.of() : List.copyOf(anyPermission);
        }

        public NavEntry(String label, String path, String permission) {
            this(label, path, permission, null);
        }
    }

    private CairnPermissions() {
    }

    /**
     * 完整清单。顺序即权限树在界面里的顺序。
     *
     * <p>{@code sensitive} 的判据是「漏授/误授会造成实质损害」：
     * 改权限策略会改变谁能看哪些数据、测试连接会真的探测业务库。
     */
    public static final List<Item> ALL = List.of(
            // 语义层
            new Item(MODULE_SEMANTIC, "语义层", Kind.MODULE, null, false),

            new Item(PAGE_MODELS, "语义模型", Kind.PAGE, MODULE_SEMANTIC, false),
            new Item(ACTION_MODEL_EDIT, "新建 / 编辑 / 发布模型", Kind.ACTION,
                    PAGE_MODELS, false),
            new Item(ACTION_MODEL_DELETE, "删除模型", Kind.ACTION, PAGE_MODELS, false),

            new Item(PAGE_ONTOLOGIES, "本体", Kind.PAGE, MODULE_SEMANTIC, false),
            new Item(ACTION_ONTOLOGY_EDIT, "新建 / 编辑 / 发布本体", Kind.ACTION,
                    PAGE_ONTOLOGIES, false),
            new Item(ACTION_ONTOLOGY_DELETE, "删除本体", Kind.ACTION,
                    PAGE_ONTOLOGIES, false),

            new Item(PAGE_LINEAGE, "血缘", Kind.PAGE, MODULE_SEMANTIC, false),
            new Item(PAGE_TRY, "试查（会真实查询数据）", Kind.PAGE, MODULE_SEMANTIC, false),

            // 治理
            new Item(MODULE_GOVERNANCE, "治理", Kind.MODULE, null, false),

            new Item(PAGE_POLICY, "权限策略", Kind.PAGE, MODULE_GOVERNANCE, false),
            new Item(ACTION_POLICY_EDIT, "编辑权限策略", Kind.ACTION, PAGE_POLICY, true),

            new Item(PAGE_AUDIT, "审计", Kind.PAGE, MODULE_GOVERNANCE, false),

            new Item(PAGE_GOVERNANCE, "健康度与责任人", Kind.PAGE, MODULE_GOVERNANCE, false),
            new Item(ACTION_GOVERNANCE_EDIT, "编辑责任人 / 发表评论", Kind.ACTION,
                    PAGE_GOVERNANCE, false),
            new Item(ACTION_HEALTH_RUN, "立即体检", Kind.ACTION, PAGE_GOVERNANCE, false),

            new Item(PAGE_DATASOURCES, "数据源", Kind.PAGE, MODULE_GOVERNANCE, false),
            new Item(ACTION_DATASOURCE_MANAGE, "登记 / 编辑 / 删除数据源", Kind.ACTION,
                    PAGE_DATASOURCES, false),
            new Item(ACTION_DATASOURCE_TEST, "测试连接（会探测业务库）", Kind.ACTION,
                    PAGE_DATASOURCES, true)
    );

    /**
     * 配置台导航。路径是浏览器里真实会访问的完整路径（含 {@code /console} 前缀），
     * 与 {@code cairn-console/src/App.vue} 的 NAV_GROUPS 一致。
     */
    public static final List<NavEntry> NAV = List.of(
            new NavEntry("模型", "/console/models", PAGE_MODELS),
            new NavEntry("本体", "/console/ontologies", PAGE_ONTOLOGIES),
            new NavEntry("血缘", "/console/lineage", PAGE_LINEAGE),
            new NavEntry("试查", "/console/try", PAGE_TRY),
            new NavEntry("权限策略", "/console/policy", PAGE_POLICY),
            new NavEntry("审计", "/console/audit", PAGE_AUDIT),
            new NavEntry("治理", "/console/governance", PAGE_GOVERNANCE),
            new NavEntry("数据源", "/console/datasources", PAGE_DATASOURCES)
    );

    /** 全部可勾选的码（不含模块节点）。 */
    public static Set<String> selectableCodes() {
        Set<String> out = new LinkedHashSet<>();
        for (Item i : ALL) {
            if (i.kind() != Kind.MODULE) {
                out.add(i.code());
            }
        }
        return Set.copyOf(out);
    }

    /** 全部页面码。用于「任一页面权限即可」的共享读接口（搜索等）。 */
    public static List<String> allPageCodes() {
        return ALL.stream()
                .filter(i -> i.kind() == Kind.PAGE)
                .map(Item::code)
                .toList();
    }
}
