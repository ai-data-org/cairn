import { createRouter, createWebHistory } from 'vue-router'
import ModelListView from './views/ModelListView.vue'
import ModelDetailView from './views/ModelDetailView.vue'
import LineageView from './views/LineageView.vue'
import CrossModelLineageView from './views/CrossModelLineageView.vue'
import OntologyListView from './views/OntologyListView.vue'
import OntologyDetailView from './views/OntologyDetailView.vue'

export const router = createRouter({
  history: createWebHistory('/console/'),
  routes: [
    { path: '/', redirect: '/models' },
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
    { path: '/ontologies', name: 'ontologies', component: OntologyListView },
    {
      path: '/ontologies/:name',
      name: 'ontology',
      component: OntologyDetailView,
      props: true,
    },
  ],
})
