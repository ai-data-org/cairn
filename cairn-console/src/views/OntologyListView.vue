<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, type OntologySummary } from '../api/admin'
import { errorMessage } from '../api/http'

/**
 * 本体列表。见 ADR-0014。
 *
 * <p>本体与模型分开：本体是**跨模型**的业务概念定义，
 * 一个组织结构本体可能被销售、人事、财务三个模型共用。
 */
const list = ref<OntologySummary[]>([])
const loading = ref(false)
const error = ref('')

const showCreate = ref(false)
const newName = ref('')
const newDesc = ref('')
const creating = ref(false)
const createError = ref('')

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    list.value = (await api.listOntologies()).ontologies
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

async function create(): Promise<void> {
  createError.value = ''
  creating.value = true
  try {
    await api.createOntology(newName.value.trim(), newDesc.value.trim())
    showCreate.value = false
    newName.value = ''
    newDesc.value = ''
    await load()
  } catch (e: unknown) {
    createError.value = errorMessage(e)
  } finally {
    creating.value = false
  }
}

onMounted(load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-title">本体</h1>
        <p class="sub">
          业务概念的层级定义。<strong>发布后</strong>，模型里声明了概念归属的字段
          可以按父概念筛选 —— 自动含子概念。
        </p>
      </div>
      <button class="btn btn-primary" type="button" @click="showCreate = true">
        新建本体
      </button>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>
    <div v-else-if="list.length === 0" class="note">
      还没有本体。没有本体时，模型的筛选不会做概念展开 —— 那是正常的默认行为。
    </div>

    <div v-else class="table-wrap">
      <table class="data">
        <thead>
          <tr>
            <th>名称</th>
            <th>说明</th>
            <th>状态</th>
            <th class="col-actions">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="o in list" :key="o.id">
            <td class="name">{{ o.name }}</td>
            <td class="desc">{{ o.description || '—' }}</td>
            <td>
              <span v-if="o.published" class="tag tag-published">
                已发布 v{{ o.publishedVersion }}
              </span>
              <span v-else class="tag tag-draft" title="没有已发布版本，概念展开不会生效">
                未发布
              </span>
            </td>
            <td class="col-actions">
              <RouterLink class="btn btn-quiet btn-sm" :to="`/ontologies/${o.name}`">
                打开
              </RouterLink>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="showCreate" class="modal-mask" @click.self="showCreate = false">
      <div class="modal" role="dialog" aria-modal="true" aria-label="新建本体">
        <h2 class="modal-title">新建本体</h2>
        <div class="form">
          <label class="field">
            <span class="label">名称</span>
            <input v-model="newName" class="input mono" placeholder="org" autocomplete="off" />
            <span class="field-note">会出现在 URL 里，只能用字母、数字、下划线、短横</span>
          </label>
          <label class="field">
            <span class="label">说明</span>
            <input v-model="newDesc" class="input" placeholder="组织结构层级" />
          </label>
          <p v-if="createError" class="note note-danger" role="alert">{{ createError }}</p>
        </div>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="showCreate = false">取消</button>
          <button
            class="btn btn-primary"
            type="button"
            :disabled="creating || !newName.trim()"
            @click="create"
          >
            {{ creating ? '创建中…' : '创建' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.name { font-family: var(--font-mono); font-weight: 600; }
.desc { max-width: 400px; color: var(--ink-soft); }
.col-actions { text-align: right; white-space: nowrap; }
.form { display: flex; flex-direction: column; gap: var(--space-4); }

.field-note {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  line-height: 1.6;
}
</style>
