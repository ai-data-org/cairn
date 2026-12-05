<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, type ModelSummary } from '../api/admin'
import { errorMessage, ApiError } from '../api/http'

/**
 * 模型列表。
 *
 * <p>这一页回答「有哪些模型、哪个能查」。**「能查」是重点** ——
 * 一个模型建了但没发布，它在配置台里看得见，但查询端用不了。
 * 不标出来的话，用户会以为是查询出了问题。
 */
const models = ref<ModelSummary[]>([])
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
    models.value = (await api.listModels()).models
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
    await api.createModel(newName.value.trim(), newDesc.value.trim())
    showCreate.value = false
    newName.value = ''
    newDesc.value = ''
    await load()
  } catch (e: unknown) {
    createError.value = e instanceof ApiError && e.code === 'bad_request'
      ? '模型名不合法：必须以字母开头，只含字母数字下划线短横'
      : errorMessage(e)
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
        <h1 class="page-title">语义模型</h1>
        <p class="sub">
          每个模型是一份 Ossie 文档。编辑产生新版本，<strong>发布后查询才会用它</strong> ——
          草稿不会影响正在跑的查询。
        </p>
      </div>
      <button class="btn btn-primary" type="button" @click="showCreate = true">
        新建模型
      </button>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>
    <div v-else-if="models.length === 0" class="note">还没有模型。</div>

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
          <tr v-for="m in models" :key="m.id">
            <td class="name">{{ m.name }}</td>
            <td class="desc">{{ m.description || '—' }}</td>
            <td>
              <span v-if="m.published" class="tag tag-published">
                已发布 v{{ m.publishedVersion }}
              </span>
              <span v-else class="tag tag-draft" title="没有已发布版本，查询端用不了">
                未发布
              </span>
            </td>
            <td class="col-actions">
              <RouterLink class="btn btn-quiet btn-sm" :to="`/models/${m.name}`">
                打开
              </RouterLink>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="showCreate" class="modal-mask" @click.self="showCreate = false">
      <div class="modal" role="dialog" aria-modal="true" aria-label="新建模型">
        <h2 class="modal-title">新建模型</h2>
        <div class="form">
          <label class="field">
            <span class="label">模型名</span>
            <input
              v-model="newName"
              class="input mono"
              placeholder="sales_v2"
              autocomplete="off"
            />
            <span class="field-note">会出现在 URL 与查询参数里，只能用字母、数字、下划线、短横</span>
          </label>
          <label class="field">
            <span class="label">说明</span>
            <input v-model="newDesc" class="input" placeholder="销售分析模型" />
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
.name {
  font-family: var(--font-mono);
  font-weight: 600;
}

.desc {
  max-width: 400px;
  color: var(--ink-soft);
}

.col-actions {
  text-align: right;
  white-space: nowrap;
}

.form {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}

.field-note {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  line-height: 1.6;
}
</style>
