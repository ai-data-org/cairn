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
import { checkSession, isAuthenticated, isIamEnabled, sessionChecked } from './composables/useSession'

export const router = createRouter({
  history: createWebHistory('/console/'),
  routes: [
    { path: '/', redirect: '/models' },
    // 登录页：IAM 模式下未登录时显示（带「使用 IAM 账号登录」按钮）
    { path: '/login', name: 'login', component: LoginView },
    { path: '/models', name: 'models', component: ModelListView },
    { path: '/models/:name', name: 'model', component: ModelDetailView, props: true },
    // 血缘单独一页而不是详情页里的一个标签：它答的是另一个问题
    // （「改这个影响谁」），而且内容多，塞进详情页会把编辑区挤没
    {
      path: '/models/:name/lineage',
      name: 'lineage',
      component: LineageView,
      props: true,
    },
    // 跨模型血缘。放在 /models 之外：它比的是**模型之间**，
    // 不是某个模型的内部结构
    {
      path: '/lineage',
      name: 'crossLineage',
      component: CrossModelLineageView,
    },
    // 权限策略。独立一页而不是塞进某个模型的设置里 ——
    // 它按「角色 × 资源」定义，不属于任何一个模型
    { path: '/policy', name: 'policy', component: PolicyView },
    // 规则编辑独立成页（而不是弹窗）：一条规则可能带行级条件与一段
    // 说明，弹窗放不下；而且保存前要能确认「改完的原文长什么样」。
    {
      path: '/policy/rules/:index',
      name: 'policyRule',
      component: PolicyEditView,
      props: true,
    },
    // 审计。与策略并列在「治理」组：一个是「允许什么」，一个是「实际发生了什么」
    { path: '/audit', name: 'audit', component: AuditView },
    // 治理。健康度 / 体检 / 责任人 / 评论 —— 回答「这些数还有人管着吗」。
    // 四项一页：它们互相引用，拆开只会让人只看第一页。
    { path: '/governance', name: 'governance', component: GovernanceView },
    // 数据源。归在「治理」：它是环境配置，不是模型内容
    { path: '/datasources', name: 'datasources', component: DataSourceView },
    // 试查。归在「语义层」：它验的是模型本身配得对不对，
    // 而不是谁能看（那是权限策略页）
    { path: '/try', name: 'try', component: TryQueryView },
    { path: '/ontologies', name: 'ontologies', component: OntologyListView },
    {
      path: '/ontologies/:name',
      name: 'ontology',
      component: OntologyDetailView,
      props: true,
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
    return { name: 'login', query: { returnTo: to.fullPath } }
  }
  if (isAuthenticated.value && to.name === 'login') {
    return { path: '/models' }
  }
  return true
})
