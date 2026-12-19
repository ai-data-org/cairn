import { createRouter, createWebHistory } from 'vue-router'
import ModelListView from './views/ModelListView.vue'
import ModelDetailView from './views/ModelDetailView.vue'
import LineageView from './views/LineageView.vue'
import CrossModelLineageView from './views/CrossModelLineageView.vue'
import OntologyListView from './views/OntologyListView.vue'
import OntologyDetailView from './views/OntologyDetailView.vue'
import PolicyView from './views/PolicyView.vue'
import PolicyEditView from './views/PolicyEditView.vue'
import AuditView from './views/AuditView.vue'
import DataSourceView from './views/DataSourceView.vue'
import TryQueryView from './views/TryQueryView.vue'
import GovernanceView from './views/GovernanceView.vue'
import LoginView from './views/LoginView.vue'
import {
  can,
  checkSession,
  isAuthenticated,
  isIamEnabled,
  sessionChecked,
} from './composables/useSession'
import { P } from './permissions'

export const router = createRouter({
  history: createWebHistory('/console/'),
  routes: [
    { path: '/', redirect: '/models' },
    // 登录页：IAM 模式下未登录时显示（带「使用 IAM 账号登录」按钮）
    { path: '/login', name: 'login', component: LoginView },
    { path: '/models', name: 'models', component: ModelListView, meta: { permission: P.PAGE_MODELS } },
    { path: '/models/:name', name: 'model', component: ModelDetailView, props: true,
      meta: { permission: P.PAGE_MODELS } },
    // 血缘单独一页而不是详情页里的一个标签：它答的是另一个问题
    // （「改这个影响谁」），而且内容多，塞进详情页会把编辑区挤没
    {
      path: '/models/:name/lineage',
      name: 'lineage',
      component: LineageView,
      props: true,
      meta: { permission: P.PAGE_LINEAGE },
    },
    // 跨模型血缘。放在 /models 之外：它比的是**模型之间**，
    // 不是某个模型的内部结构
    {
      path: '/lineage',
      name: 'crossLineage',
      component: CrossModelLineageView,
      meta: { permission: P.PAGE_LINEAGE },
    },
    // 权限策略。独立一页而不是塞进某个模型的设置里 ——
    // 它按「角色 × 资源」定义，不属于任何一个模型
    { path: '/policy', name: 'policy', component: PolicyView, meta: { permission: P.PAGE_POLICY } },
    // 规则编辑独立成页（而不是弹窗）：一条规则可能带行级条件与一段
    // 说明，弹窗放不下；而且保存前要能确认「改完的原文长什么样」。
    {
      path: '/policy/rules/:index',
      name: 'policyRule',
      component: PolicyEditView,
      props: true,
      meta: { permission: P.PAGE_POLICY },
    },
    // 审计。与策略并列在「治理」组：一个是「允许什么」，一个是「实际发生了什么」
    { path: '/audit', name: 'audit', component: AuditView, meta: { permission: P.PAGE_AUDIT } },
    // 治理。健康度 / 体检 / 责任人 / 评论 —— 回答「这些数还有人管着吗」。
    // 四项一页：它们互相引用，拆开只会让人只看第一页。
    { path: '/governance', name: 'governance', component: GovernanceView,
      meta: { permission: P.PAGE_GOVERNANCE } },
    // 数据源。归在「治理」：它是环境配置，不是模型内容
    { path: '/datasources', name: 'datasources', component: DataSourceView,
      meta: { permission: P.PAGE_DATASOURCES } },
    // 试查。归在「语义层」：它验的是模型本身配得对不对，
    // 而不是谁能看（那是权限策略页）
    { path: '/try', name: 'try', component: TryQueryView, meta: { permission: P.PAGE_TRY } },
    { path: '/ontologies', name: 'ontologies', component: OntologyListView,
      meta: { permission: P.PAGE_ONTOLOGIES } },
    {
      path: '/ontologies/:name',
      name: 'ontology',
      component: OntologyDetailView,
      props: true,
      meta: { permission: P.PAGE_ONTOLOGIES },
    },
  ],
})

/**
 * 全局守卫（阶段 2）：首次导航时向 /bff/me 确认会话。
 * - IAM 启用且未登录：跳登录页（保留 returnTo 深链接）
 * - IAM 关闭（/bff/me 404）：放行，保持旧的无登录模式
 */
router.beforeEach(async (to) => {
  if (!sessionChecked.value) {
    await checkSession()
  }
  if (!isIamEnabled.value) {
    return true
  }
  if (!isAuthenticated.value && to.name !== 'login') {
    // 路由 history base 是 /console/，to.fullPath 不带 base；returnTo 要的是浏览器地址
    return { name: 'login', query: { returnTo: '/console' + to.fullPath } }
  }
  if (isAuthenticated.value && to.name === 'login') {
    return { path: '/models' }
  }
  // 阶段 3：路由级页面权限。IAM 关闭时 can() 恒为 true（旧模式不受影响）。
  // 没有页面权限的深链接直接回落到有权限的第一页，避免停在空白/403。
  const required = to.meta.permission as string | undefined
  if (required && !can(required)) {
    const first = firstAllowedPath()
    return first && first !== to.path ? { path: first } : true
  }
  return true
})

/** 当前身份第一个可进入的页面（按导航顺序），一个都没有时返回 null。 */
function firstAllowedPath(): string | null {
  const ordered: Array<[string, string]> = [
    [P.PAGE_MODELS, '/models'],
    [P.PAGE_ONTOLOGIES, '/ontologies'],
    [P.PAGE_LINEAGE, '/lineage'],
    [P.PAGE_TRY, '/try'],
    [P.PAGE_POLICY, '/policy'],
    [P.PAGE_AUDIT, '/audit'],
    [P.PAGE_GOVERNANCE, '/governance'],
    [P.PAGE_DATASOURCES, '/datasources'],
  ]
  return ordered.find(([code]) => can(code))?.[1] ?? null
}
