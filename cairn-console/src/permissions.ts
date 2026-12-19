/**
 * 功能权限码（Cairn 配置台）。
 *
 * 与后端 `CairnPermissions` 一一对应，由后端启动时上报给 IAM。
 * **写常量而不是到处拼裸字符串**：打错一个字母不会报错，
 * 只会表现为「这个按钮永远不出现」，极难发现。
 *
 * 只有 IAM 模式（`isIamEnabled`）下这些码才参与判定；IAM 关闭时
 * `useSession.can()` 一律返回 true，界面保持旧的无登录模式全部可见。
 */
export const P = {
  // 语义层
  PAGE_MODELS: 'cairn.page.models',
  ACTION_MODEL_EDIT: 'cairn.action.model.edit',
  ACTION_MODEL_DELETE: 'cairn.action.model.delete',

  PAGE_ONTOLOGIES: 'cairn.page.ontologies',
  ACTION_ONTOLOGY_EDIT: 'cairn.action.ontology.edit',
  ACTION_ONTOLOGY_DELETE: 'cairn.action.ontology.delete',

  PAGE_LINEAGE: 'cairn.page.lineage',
  PAGE_TRY: 'cairn.page.try',

  // 治理
  PAGE_POLICY: 'cairn.page.policy',
  ACTION_POLICY_EDIT: 'cairn.action.policy.edit',

  PAGE_AUDIT: 'cairn.page.audit',

  PAGE_GOVERNANCE: 'cairn.page.governance',
  ACTION_GOVERNANCE_EDIT: 'cairn.action.governance.edit',
  ACTION_HEALTH_RUN: 'cairn.action.health.run',

  PAGE_DATASOURCES: 'cairn.page.datasources',
  ACTION_DATASOURCE_MANAGE: 'cairn.action.datasource.manage',
  ACTION_DATASOURCE_TEST: 'cairn.action.datasource.test',
} as const

export type PermissionCode = (typeof P)[keyof typeof P]

/** 内置超管角色码：与后端 `PermissionChecker.SUPER_ADMIN_ROLE` 一致，自动拥有全部权限。 */
export const SUPER_ADMIN_ROLE = 'super_admin'

/** 通配权限：只放行 `cairn.` 前缀的码。 */
export const CAIRN_WILDCARD = 'cairn.*'
