import { createRouter, createWebHistory } from 'vue-router'
import ModelListView from './views/ModelListView.vue'
import ModelDetailView from './views/ModelDetailView.vue'
import OntologyListView from './views/OntologyListView.vue'
import OntologyDetailView from './views/OntologyDetailView.vue'

export const router = createRouter({
  history: createWebHistory('/console/'),
  routes: [
    { path: '/', redirect: '/models' },
    { path: '/models', name: 'models', component: ModelListView },
    { path: '/models/:name', name: 'model', component: ModelDetailView, props: true },
    { path: '/ontologies', name: 'ontologies', component: OntologyListView },
    {
      path: '/ontologies/:name',
      name: 'ontology',
      component: OntologyDetailView,
      props: true,
    },
  ],
})
