import { createRouter, createWebHistory } from 'vue-router'
import ModelListView from './views/ModelListView.vue'
import ModelDetailView from './views/ModelDetailView.vue'

export const router = createRouter({
  history: createWebHistory('/console/'),
  routes: [
    { path: '/', redirect: '/models' },
    { path: '/models', name: 'models', component: ModelListView },
    { path: '/models/:name', name: 'model', component: ModelDetailView, props: true },
  ],
})
