<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api, type ModelSummary } from '../api/admin'
import { errorMessage, ApiError } from '../api/http'
import Pager from '../components/Pager.vue'
import { can } from '../composables/useSession'
import { P } from '../permissions'

/**
 * 模型列表。
 *
 * <p>这一页回答「有哪些模型、哪个能查」。**「能查」是重点** ——
 * 一个模型建了但没发布，它在配置台里看得见，但查询端用不了。
 * 不标出来的话，用户会以为是查询出了问题。
 */
const canEdit = computed(() => can(P.ACTION_MODEL_EDIT))
const canDelete = computed(() => can(P.ACTION_MODEL_DELETE))

const models = ref<ModelSummary[]>([])
const loading = ref(false)
const error = ref('')

/**
 * 筛选条件。
 *
 * `status` 与统计卡片联动 —— 点「未发布」那张卡就等于选了未发布。
 * 同一个状态有两个入口，必须共用一份状态，否则会出现
 * 「卡片高亮了但列表没筛」。
 */
const keyword = ref('')
type StatusFilter = 'all' | 'published' | 'unpublished' | 'pending'
const status = ref<StatusFilter>('all')

const MODELS_PAGE_SIZE = 10

/**
 * 筛选与分页都在**服务端**。
 *
 * 前端筛选只能筛「已经拿到的」—— 分页之后已经拿到的只有一页，
 * 搜「retail」会搜不到第 3 页的模型，而一个只在部分数据上生效的
 * 搜索比没有搜索更糟。
 */
const page = ref(1)
const total = ref(0)
const serverTotals = ref<{ published: number; unpublished: number; pending: number } | null>(null)
const pageCount = computed(() => Math.max(1, Math.ceil(total.value / MODELS_PAGE_SIZE)))
const visible = computed(() => models.value)
const pageSize = MODELS_PAGE_SIZE

/** 统计条的数字来自服务端全量，不是当前页 —— 当前页的统计没有意义。 */
const stats = computed(() => ({
  total: serverTotals.value
    ? serverTotals.value.published + serverTotals.value.unpublished
    : models.value.length,
  published: serverTotals.value?.published ?? 0,
  unpublished: serverTotals.value?.unpublished ?? 0,
  pending: serverTotals.value?.pending ?? 0,
}))

/**
 * 改筛选条件时回到第一页。
 *
 * 不回的话，用户在「第 5 页」改关键字会看到空列表 ——
 * 因为新条件下只有 2 页。
 */
let searchTimer: ReturnType<typeof setTimeout> | undefined
watch([keyword, status], () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    page.value = 1
    void load()
  }, 250)
})
watch(page, () => void load())

/** 点统计卡片切换筛选。再点一次同一个卡片 = 取消筛选。 */
function toggleStatus(s: StatusFilter): void {
  status.value = status.value === s ? 'all' : s
}

function resetFilters(): void {
  keyword.value = ''
  status.value = 'all'
}

const hasFilter = computed(() => keyword.value.trim() !== '' || status.value !== 'all')

/**
 * 当前生效的筛选条件，用自然语言说出来。
 *
 * 空态只说「没有匹配的模型」是不够的 —— 用户往往会忘记自己还开着
 * 某个状态筛选（尤其是点了统计卡片之后，卡片高亮在页面上方，
 * 滚动后就看不见了）。把条件念出来，他立刻知道该清哪一个。
 */
const STATUS_LABEL: Record<StatusFilter, string> = {
  all: '',
  published: '已发布',
  unpublished: '未发布',
  pending: '有草稿待发布',
}

const filterSummary = computed(() => {
  const parts: string[] = []
  if (keyword.value.trim()) {
    parts.push(`关键字「${keyword.value.trim()}」`)
  }
  if (status.value !== 'all') {
    parts.push(`状态「${STATUS_LABEL[status.value]}」`)
  }
  return parts.join(' + ')
})

/** 时间只显示到分钟，且用本地时间 —— ISO 串直接给人看太吵 */
function fmtTime(iso: string | undefined): string {
  if (!iso) {
    return '—'
  }
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) {
    return '—'
  }
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

// ── 删除（软删除，ADR 未单独成文：见 ModelStore.delete 的注释）──
/**
 * 待确认删除的模型。null = 没有待处理。
 *
 * 删除不可撤销，而且**已发布过的模型删掉后 `/query` 会开始返回 409** ——
 * 所以先弹确认，并把后果写清楚，而不是一点就删。
 */
const pendingDelete = ref<ModelSummary | null>(null)
const deleting = ref<string | null>(null)
const deleteError = ref('')

function askDelete(m: ModelSummary): void {
  deleteError.value = ''
  pendingDelete.value = m
}

async function confirmDelete(): Promise<void> {
  if (!pendingDelete.value) return
  const name = pendingDelete.value.name
  deleting.value = name
  deleteError.value = ''
  try {
    await api.deleteModel(name)
    pendingDelete.value = null
    await load()
  } catch (e: unknown) {
    // 删除失败要留在弹窗里 —— 关掉它用户就不知道发生了什么
    deleteError.value = errorMessage(e)
  } finally {
    deleting.value = null
  }
}

const showCreate = ref(false)
const newName = ref('')
const newDesc = ref('')
const creating = ref(false)
const createError = ref('')

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const r = await api.listModels({
      keyword: keyword.value.trim() || undefined,
      status: status.value === 'all' ? undefined : status.value,
      page: page.value,
      size: MODELS_PAGE_SIZE,
    })
    models.value = r.models
    total.value = r.total ?? r.models.length
    if (r.totals) {
      serverTotals.value = r.totals
    }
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
      <button v-if="canEdit" class="btn btn-primary" type="button" @click="showCreate = true">
        新建模型
      </button>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else>
      <!-- 统计条。点卡片即筛选，再点一次取消 -->
      <div class="stats">
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'all' }"
          @click="status = 'all'"
        >
          <b>{{ stats.total }}</b>
          <span class="stat-label">模型总数</span>
        </button>
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'published' }"
          @click="toggleStatus('published')"
        >
          <b>{{ stats.published }}</b>
          <span class="stat-label">已发布（可查询）</span>
        </button>
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'unpublished' }"
          @click="toggleStatus('unpublished')"
        >
          <b :class="{ 'stat-warn': stats.unpublished > 0 }">{{ stats.unpublished }}</b>
          <span class="stat-label">未发布（查询端用不了）</span>
        </button>
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'pending' }"
          @click="toggleStatus('pending')"
        >
          <b :class="{ 'stat-warn': stats.pending > 0 }">{{ stats.pending }}</b>
          <span class="stat-label">有草稿待发布</span>
        </button>
      </div>

      <!-- 工具栏 -->
      <div class="toolbar-card">
        <div class="toolbar">
          <label class="search">
            <svg class="search-icon" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <circle cx="7" cy="7" r="4.5" stroke="currentColor" stroke-width="1.4" />
              <path d="m10.5 10.5 3 3" stroke="currentColor" stroke-width="1.4"
                stroke-linecap="round" />
            </svg>
            <input
              v-model="keyword"
              type="search"
              placeholder="搜索模型名或说明…"
              aria-label="搜索模型"
            />
          </label>
          <select v-model="status" class="select" aria-label="按状态筛选">
            <option value="all">全部状态</option>
            <option value="published">已发布</option>
            <option value="unpublished">未发布</option>
            <option value="pending">有草稿待发布</option>
          </select>
          <button
            v-if="hasFilter"
            class="reset"
            type="button"
            @click="resetFilters"
          >
            清空筛选
          </button>
          <span class="count">{{ total }} / {{ stats.total }}</span>
        </div>
      </div>

      <!-- 空态要分两种：一条都没有 vs 筛完没结果 -->
      <div v-if="models.length === 0 && !hasFilter" class="note list-empty empty-card">
        <p><strong>还没有模型。</strong></p>
        <p>点右上角「新建模型」开始 —— 一个模型是一份 Ossie 文档。</p>
      </div>

      <div v-else-if="models.length === 0 && hasFilter" class="note list-empty empty-card">
        <p><strong>没有匹配的模型。</strong></p>
        <p>当前条件：{{ filterSummary }}。试试换个关键字，或清空筛选。</p>
        <button class="btn btn-quiet btn-sm" type="button" @click="resetFilters">
          清空筛选
        </button>
      </div>

      <div v-else class="table-card">
        <table class="data">
          <thead>
            <tr>
              <th>名称</th>
              <th>说明</th>
              <th>状态</th>
              <th>版本</th>
              <th>最后发布</th>
              <th>最后改动</th>
              <th class="col-actions">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="m in visible" :key="m.id">
              <td class="name mono">{{ m.name }}</td>
              <td class="cell-text" data-label="说明">{{ m.description || '—' }}</td>
              <td data-label="状态">
                <span class="tag-list">
                <span v-if="m.published" class="tag tag-published">
                  已发布 v{{ m.publishedVersion }}
                </span>
                <span v-else class="tag tag-draft" title="没有已发布版本，查询端用不了">
                  未发布
                </span>
                <span
                  v-if="m.draftCount > 0"
                  class="tag tag-warn"
                  :title="`有 ${m.draftCount} 个草稿还没发布`"
                >
                  {{ m.draftCount }} 个草稿
                </span>
                </span>
              </td>
              <td class="num" data-label="版本">{{ m.versionCount ?? 0 }}</td>
              <td class="time mono" data-label="最后发布">{{ fmtTime(m.lastPublishedAt) }}</td>
              <td class="time mono" data-label="最后改动">
                {{ m.lastUpdatedBy || '—' }}
              </td>
              <td class="col-actions">
                <span class="row-actions">
                  <RouterLink class="btn btn-quiet btn-sm" :to="`/models/${m.name}`">
                    打开
                  </RouterLink>
                  <RouterLink
                    v-if="m.published"
                    class="btn btn-quiet btn-sm"
                    :to="`/models/${m.name}/lineage`"
                    title="指标读了哪些列、改一个列会影响谁"
                  >
                    血缘
                  </RouterLink>
                  <button v-if="canDelete" class="btn btn-quiet btn-sm btn-danger-text" type="button"
                    :disabled="deleting === m.name"
                    @click="askDelete(m)">
                    {{ deleting === m.name ? '删除中…' : '删除' }}
                  </button>
                </span>
              </td>
            </tr>
          </tbody>
        </table>

        <!-- 始终显示：即使只有一页，"共 N 条"也是有用的信息，
             而且用户不会因为「看不到分页」以为列表是全部。 -->
        <Pager
          :page="page - 1"
          :page-count="pageCount"
          :total="total"
          :page-size="pageSize"
          @update:page="(p: number) => (page = p + 1)"
        />
      </div>
    </template>

    <!-- 删除确认。**必须弹窗而不是一点就删** —— 删除不可撤销，
         而且已发布过的模型删掉后 /query 会开始返回 409。 -->
    <div v-if="pendingDelete" class="modal-mask" @click.self="pendingDelete = null">
      <div class="modal" role="dialog" aria-modal="true" aria-label="删除模型">
        <h2 class="modal-title">删除「{{ pendingDelete.name }}」？</h2>
        <div class="publish-warning">
          <p>
            删除后它<strong>不再出现在列表里</strong>，
            用它的查询会收到 <code class="code-inline">409 model_not_published</code>。
          </p>
          <p v-if="pendingDelete.published" class="note note-warn">
            <strong>这个模型已经发布过。</strong>
            删除会让<strong>所有正在用它查询的请求立刻失败</strong>。
            如果只是想停用某个版本，更好的做法是发布一版修正后的配置。
          </p>
          <p class="field-note">
            发布历史（谁在什么时候发布了哪一版）<strong>会保留在数据库里</strong>，
            出问题时仍可回溯。这里删的是「它还能不能被查询与编辑」。
          </p>
        </div>
        <p v-if="deleteError" class="note note-danger" role="alert">{{ deleteError }}</p>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="pendingDelete = null">
            取消
          </button>
          <button class="btn btn-danger" type="button"
            :disabled="deleting === pendingDelete.name" @click="confirmDelete">
            {{ deleting === pendingDelete.name ? '删除中…' : '确认删除' }}
          </button>
        </div>
      </div>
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
.empty-card {
  background: var(--surface);
  padding: var(--space-5);
  box-shadow: var(--shadow-xs);
}
</style>
