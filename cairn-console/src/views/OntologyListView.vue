<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type OntologySummary } from '../api/admin'
import { errorMessage } from '../api/http'
import Pager from '../components/Pager.vue'
import { useFilteredList, contains } from '../composables/useFilteredList'
import { can } from '../composables/useSession'
import { P } from '../permissions'

/**
 * 本体列表。见 ADR-0014。
 *
 * <p>本体与模型分开：本体是**跨模型**的业务概念定义，
 * 一个组织结构本体可能被销售、人事、财务三个模型共用。
 */
const list = ref<OntologySummary[]>([])
const loading = ref(false)
const error = ref('')

/** 新建/编辑本体；没有权限时隐藏入口（后端同样会 403）。 */
const canEdit = computed(() => can(P.ACTION_ONTOLOGY_EDIT))
/** 删除本体是单独权限码。 */
const canDelete = computed(() => can(P.ACTION_ONTOLOGY_DELETE))

/** 筛选与分页。规则与模型列表一致，见 useFilteredList。 */
const keyword = ref('')
type StatusFilter = 'all' | 'published' | 'unpublished' | 'pending'
const status = ref<StatusFilter>('all')

const ONTO_PAGE_SIZE = 10

const { page, filtered, pageCount, visible, pageSize } = useFilteredList(
  () => list.value,
  (o) => {
    if (!contains(o.name, keyword.value) && !contains(o.description, keyword.value)) {
      return false
    }
    switch (status.value) {
      case 'published':
        return o.published === true
      case 'unpublished':
        return o.published !== true
      case 'pending':
        return o.draftCount > 0
      default:
        return true
    }
  },
  ONTO_PAGE_SIZE,
)

/**
 * 汇总。本体的「概念数」比版本数更有意义 ——
 * 它是这个本体实际承载了多少业务概念。
 */
const stats = computed(() => {
  const all = list.value
  return {
    total: all.length,
    published: all.filter((o) => o.published).length,
    unpublished: all.filter((o) => !o.published).length,
    pending: all.filter((o) => o.draftCount > 0).length,
    concepts: all.reduce((n, o) => n + (o.conceptCount ?? 0), 0),
  }
})

function toggleStatus(s: StatusFilter): void {
  status.value = status.value === s ? 'all' : s
}

function resetFilters(): void {
  keyword.value = ''
  status.value = 'all'
}

const hasFilter = computed(() => keyword.value.trim() !== '' || status.value !== 'all')

/** 当前生效的筛选条件。见 ModelListView 里的同一段说明。 */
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

// ── 删除（软删除）──
/**
 * 待确认删除的本体。null = 没有待处理。
 *
 * **生效中的本体在界面上直接禁用删除按钮**，同时在确认弹窗里
 * 也再讲一次原因 —— 但真正的拦截在后端（409），前端只是提前告知。
 * 不依赖前端拦截：用户可能绕过界面直接调 API。
 */
const pendingDelete = ref<OntologySummary | null>(null)
const deleting = ref<string | null>(null)
const deleteError = ref('')

function askDelete(o: OntologySummary): void {
  deleteError.value = ''
  pendingDelete.value = o
}

async function confirmDelete(): Promise<void> {
  if (!pendingDelete.value) return
  const name = pendingDelete.value.name
  deleting.value = name
  deleteError.value = ''
  try {
    await api.deleteOntology(name)
    pendingDelete.value = null
    await load()
  } catch (e: unknown) {
    // 409（正在生效）也要显示在弹窗里，别让用户以为删成功了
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
      <button v-if="canEdit" class="btn btn-primary" type="button" @click="showCreate = true">
        新建本体
      </button>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else>
      <div class="stats">
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'all' }"
          @click="status = 'all'"
        >
          <b>{{ stats.total }}</b>
          <span class="stat-label">本体总数</span>
        </button>
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'published' }"
          @click="toggleStatus('published')"
        >
          <b>{{ stats.published }}</b>
          <span class="stat-label">已发布（展开生效）</span>
        </button>
        <button
          type="button"
          class="stat"
          :class="{ 'stat-active': status === 'unpublished' }"
          @click="toggleStatus('unpublished')"
        >
          <b :class="{ 'stat-warn': stats.unpublished > 0 }">{{ stats.unpublished }}</b>
          <span class="stat-label">未发布（不生效）</span>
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
              placeholder="搜索本体名或说明…"
              aria-label="搜索本体"
            />
          </label>
          <select v-model="status" class="select" aria-label="按状态筛选">
            <option value="all">全部状态</option>
            <option value="published">已发布</option>
            <option value="unpublished">未发布</option>
            <option value="pending">有草稿待发布</option>
          </select>
          <button v-if="hasFilter" class="reset" type="button" @click="resetFilters">
            清空筛选
          </button>
          <span class="count">{{ filtered.length }} / {{ stats.total }}</span>
        </div>
      </div>

      <div v-if="list.length === 0" class="note list-empty empty-card">
        <p><strong>还没有本体。</strong></p>
        <p>
          没有本体时，模型的筛选不会做概念展开 —— 那是正常的默认行为。
          想让「按父概念筛自动含子概念」，先建一个。
        </p>
      </div>

      <div v-else-if="filtered.length === 0" class="note list-empty empty-card">
        <p><strong>没有匹配的本体。</strong></p>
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
              <th>概念</th>
              <th>版本</th>
              <th>最后发布</th>
              <th>最后改动</th>
              <th class="col-actions">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="o in visible" :key="o.id">
              <td class="name mono">{{ o.name }}</td>
              <td class="cell-text" data-label="说明">{{ o.description || '—' }}</td>
              <td data-label="状态">
                <span class="tag-list">
                <!-- 生效标记放最前：多个本体都能「已发布」，但只有一个在起作用。
                     不标出来的话，用户看到两个已发布，不知道哪个的概念层级生效。 -->
                <span
                  v-if="o.active"
                  class="tag tag-active"
                  title="查询编译当前用的就是这个本体的概念层级"
                >
                  生效中
                </span>
                <span v-if="o.published" class="tag tag-published">
                  已发布 v{{ o.publishedVersion }}
                </span>
                <span v-else class="tag tag-draft" title="没有已发布版本，概念展开不会生效">
                  未发布
                </span>
                <span
                  v-if="o.published && !o.active"
                  class="tag tag-archived"
                  title="已发布，但当前生效的是另一个本体（最近发布那个）"
                >
                  未生效
                </span>
                <span
                  v-if="o.draftCount > 0"
                  class="tag tag-warn"
                  :title="`有 ${o.draftCount} 个草稿还没发布`"
                >
                  {{ o.draftCount }} 个草稿
                </span>
                </span>
              </td>
              <td class="num" data-label="概念">{{ o.conceptCount ?? 0 }}</td>
              <td class="num" data-label="版本">{{ o.versionCount ?? 0 }}</td>
              <td class="time mono" data-label="最后发布">{{ fmtTime(o.lastPublishedAt) }}</td>
              <td class="time mono" data-label="最后改动">{{ o.lastUpdatedBy || '—' }}</td>
              <td class="col-actions">
                <span class="row-actions">
                  <RouterLink class="btn btn-quiet btn-sm" :to="`/ontologies/${o.name}`">
                    打开
                  </RouterLink>
                  <button v-if="canDelete" class="btn btn-quiet btn-sm btn-danger-text" type="button"
                    :disabled="o.active || deleting === o.name"
                    :title="o.active ? '正在生效的本体不能删除 —— 删掉会让按概念筛选静默不展开' : ''"
                    @click="askDelete(o)">
                    {{ deleting === o.name ? '删除中…' : '删除' }}
                  </button>
                </span>
              </td>
            </tr>
          </tbody>
        </table>

        <!-- 始终显示：即使只有一页，"共 N 条"也是有用的信息，
             而且用户不会因为「看不到分页」以为列表是全部。 -->
        <Pager
          v-model:page="page"
          :page-count="pageCount"
          :total="filtered.length"
          :page-size="pageSize"
        />
      </div>

      <p class="stat-foot">
        共 {{ stats.concepts }} 个概念在已发布的本体里。
      </p>
    </template>

    <!-- 删除确认 -->
    <div v-if="pendingDelete" class="modal-mask" @click.self="pendingDelete = null">
      <div class="modal" role="dialog" aria-modal="true" aria-label="删除本体">
        <h2 class="modal-title">删除「{{ pendingDelete.name }}」？</h2>
        <div class="publish-warning">
          <p>删除后它<strong>不再出现在列表里</strong>，也不再生效。</p>
          <p v-if="pendingDelete.published" class="note note-warn">
            <strong>这个本体已经发布过。</strong>
            所有模型里声明了概念归属、且指向这个概念层级的字段，
            <strong>按概念筛选时都不再展开子类型</strong> —— 查询照跑，
            但结果会少掉子概念。这正是最难被发现的那种错。
          </p>
          <p class="field-note">
            如果它当前正在生效，后端会拒绝删除（409）。
            要删它，先发布另一个本体顶替。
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
.empty-card {
  background: var(--surface);
  padding: var(--space-5);
  box-shadow: var(--shadow-xs);
}
</style>
