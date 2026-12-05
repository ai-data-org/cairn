<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api, type OntologyVersion } from '../api/admin'
import { ApiError, errorMessage } from '../api/http'

/**
 * 本体的编辑页。见 ADR-0014。
 *
 * <p>形态与模型详情页一致（版本列表 + 编辑器 + 发布），
 * 但**校验规则不同**：本体不能有环 —— 存草稿时就会拒绝。
 *
 * <p>这里没有「预览」：本体的效果体现在模型的查询上，
 * 单独预览一个本体没有意义。要看效果，去模型页按概念筛选。
 */
const props = defineProps<{ name: string }>()

const versions = ref<Omit<OntologyVersion, 'doc'>[]>([])
const current = ref<OntologyVersion | null>(null)
const doc = ref('')
const loading = ref(false)
const error = ref('')

const dirty = computed(() => current.value !== null && doc.value !== current.value.doc)

const saving = ref(false)
const saveError = ref('')
const saveOk = ref('')

const publishing = ref(false)
const publishError = ref('')

const actor = ref(localStorage.getItem('cairn.actor') || 'anonymous')
watch(actor, (v) => localStorage.setItem('cairn.actor', v))

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const res = await api.listOntologyVersions(props.name)
    versions.value = res.versions
    const published = res.versions.find((v) => v.status === 'PUBLISHED')
    const draft = res.versions.find((v) => v.status === 'DRAFT')
    const target = published ?? draft ?? res.versions[0]
    if (target) await open(target.id)
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

async function open(id: number): Promise<void> {
  try {
    const v = await api.getOntologyVersion(id)
    current.value = v
    doc.value = v.doc ?? ''
    saveError.value = ''
    saveOk.value = ''
    publishError.value = ''
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

async function save(): Promise<void> {
  if (!current.value) return
  saving.value = true
  saveError.value = ''
  saveOk.value = ''
  try {
    const updated = await api.updateOntologyDraft(
      current.value.id, doc.value, current.value.rev, actor.value)
    current.value = updated
    doc.value = updated.doc ?? ''
    saveOk.value = `已保存（rev ${updated.rev}）`
    const idx = versions.value.findIndex((v) => v.id === updated.id)
    if (idx >= 0) {
      const { doc: _omit, ...meta } = updated
      versions.value[idx] = meta
    }
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      saveError.value = '有人先改了这个版本。你的改动还在编辑器里 —— 复制出去，刷新后再粘贴。'
    } else {
      // 校验失败（比如带环）走这里 —— 消息里会说清是哪个概念
      saveError.value = errorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

/**
 * 新草稿的起始内容。
 *
 * **空本体时必须给模板，不能给空字符串。**
 * 之前空本体点「新草稿」会发一个空 doc，后端校验「文档不能为空」，
 * 用户看到的是 `缺少字段：doc` —— 那是新用户必然撞上的第一个错误，
 * 而且它没告诉他该写什么。
 *
 * 模板本身也是「能跑通的例子」：两级层级而不是一个孤立概念。
 * 只有父概念时，闭包展开是空操作 —— 用户发布完回模型里筛一次，
 * 什么都不会多出来，他会以为整个功能没生效。
 *
 * `extends` 必须是**数组**（`extends: [Dept]`），写成标量会被解析器拒绝。
 */
function initialDoc(): string {
  if (current.value?.doc) return current.value.doc
  if (doc.value.trim()) return doc.value
  return `name: ${props.name}
ontology:
  # 概念层级。发布后，模型里把字段的归属设成 Dept，
  # 查询时按 Dept 筛选会自动带上 TechDept / RndDept / SalesDept。
  #
  #   extends 必须写成数组：extends: [Type]
  #   不能有环：A extends B 且 B extends A 会被拒绝
  - concept: Dept
    type: EntityType
    description: 部门（父概念）
  - concept: TechDept
    type: EntityType
    extends: [Dept]
    description: 技术线
  - concept: RndDept
    type: EntityType
    extends: [TechDept]
    description: 研发
  - concept: SalesDept
    type: EntityType
    extends: [Dept]
    description: 销售
`
}

async function newDraft(): Promise<void> {
  try {
    await api.createOntologyDraft(props.name, initialDoc(), actor.value)
    await load()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

async function publish(): Promise<void> {
  if (!current.value) return
  publishing.value = true
  publishError.value = ''
  try {
    await api.publishOntology(current.value.id, actor.value)
    await load()
    saveOk.value = '已发布。所有后续查询将用这个本体的概念闭包。'
  } catch (e: unknown) {
    publishError.value = errorMessage(e)
  } finally {
    publishing.value = false
  }
}

function statusTag(s: string): string {
  return s === 'PUBLISHED' ? 'tag-published' : s === 'DRAFT' ? 'tag-draft' : 'tag-archived'
}

function statusLabel(s: string): string {
  return s === 'PUBLISHED' ? '已发布' : s === 'DRAFT' ? '草稿' : '已归档'
}

onMounted(load)
watch(() => props.name, load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <p class="crumb"><RouterLink to="/ontologies">本体</RouterLink> / {{ name }}</p>
        <h1 class="page-title mono">{{ name }}</h1>
      </div>
      <label class="actor field">
        <span class="label">操作人</span>
        <input v-model="actor" class="input" aria-label="操作人" />
      </label>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <div v-else class="layout">
      <aside class="versions" aria-label="版本列表">
        <div class="versions-head">
          <span class="label">版本</span>
          <button class="btn btn-quiet btn-sm" type="button" @click="newDraft">
            ＋ 新草稿
          </button>
        </div>
        <button
          v-for="v in versions"
          :key="v.id"
          type="button"
          class="version"
          :class="{ active: current?.id === v.id }"
          @click="open(v.id)"
        >
          <span class="version-no mono">v{{ v.versionNo }}</span>
          <span class="tag" :class="statusTag(v.status)">{{ statusLabel(v.status) }}</span>
          <span class="version-by">{{ v.updatedBy || v.createdBy || '—' }}</span>
        </button>
      </aside>

      <div v-if="current" class="editor-area">
        <div class="editor-head">
          <div class="editor-title">
            <span class="mono">v{{ current.versionNo }}</span>
            <span class="tag" :class="statusTag(current.status)">{{ statusLabel(current.status) }}</span>
            <span v-if="dirty" class="tag tag-danger">未保存</span>
          </div>
          <div class="editor-actions">
            <button
              class="btn btn-primary btn-sm"
              type="button"
              :disabled="saving || !dirty || current.status !== 'DRAFT'"
              @click="save"
            >
              {{ saving ? '保存中…' : '保存' }}
            </button>
            <button
              v-if="current.status === 'DRAFT'"
              class="btn btn-publish btn-sm"
              type="button"
              :disabled="publishing || dirty"
              :title="dirty ? '先保存再发布' : '发布后所有查询将用这个概念层级'"
              @click="publish"
            >
              {{ publishing ? '发布中…' : '发布' }}
            </button>
          </div>
        </div>

        <p v-if="saveError" class="note note-danger" role="alert">{{ saveError }}</p>
        <p v-if="saveOk" class="note note-ok">{{ saveOk }}</p>
        <p v-if="publishError" class="note note-danger" role="alert">{{ publishError }}</p>
        <p v-if="current.status !== 'DRAFT'" class="note">
          这个版本是{{ statusLabel(current.status) }}状态，<strong>不可修改</strong>。
          要改内容请新建一个草稿。
        </p>

        <textarea
          v-model="doc"
          class="editor mono"
          spellcheck="false"
          :readonly="current.status !== 'DRAFT'"
          aria-label="Ossie 本体文档"
        />

        <div class="hint">
          <h3 class="hint-title">概念层级怎么写</h3>
          <pre class="hint-code mono">ontology:
  - {concept: Dept, type: EntityType}
  - {concept: TechDept, type: EntityType, extends: [Dept]}
  - {concept: RndDept, type: EntityType, extends: [TechDept]}</pre>
          <p class="hint-note">
            发布后，模型里声明了「概念归属」的字段可以按父概念筛选 ——
            <code class="mono">= 'TechDept'</code> 会编译成
            <code class="mono">IN ('TechDept', 'RndDept')</code>。
            <strong>不能有环</strong>，保存时会校验。
          </p>
        </div>
      </div>

      <div v-else class="note empty-state">
        <p><strong>这个本体还没有任何版本。</strong></p>
        <p>
          点和上面的「＋ 新草稿」开始 —— 会给你一份带两级示例的概念层级，
          改完保存、再发布。
        </p>
        <button class="btn btn-primary btn-sm" type="button" @click="newDraft">
          ＋ 新草稿
        </button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.crumb {
  margin-bottom: var(--space-1);
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.crumb a { color: var(--ink-soft); text-decoration: none; }
.crumb a:hover { color: var(--ink); }

.actor { width: 180px; flex-shrink: 0; }

.layout {
  display: grid;
  grid-template-columns: 200px minmax(0, 1fr);
  gap: var(--space-5);
  align-items: start;
}

@media (max-width: 860px) {
  .layout { grid-template-columns: minmax(0, 1fr); }
}

.versions {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--space-2);
  background: var(--surface);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
}

.versions-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: var(--space-1) var(--space-2) var(--space-2);
}

.version {
  display: grid;
  grid-template-columns: auto 1fr;
  gap: 2px var(--space-2);
  padding: var(--space-2) var(--space-3);
  border: none;
  border-radius: var(--radius);
  background: transparent;
  text-align: left;
  font-family: inherit;
  font-size: var(--text-sm);
  color: var(--ink-soft);
  cursor: pointer;
}

.version:hover { background: var(--surface-sunk); }
.version.active { background: var(--accent-soft); color: var(--ink); }
.version-no { font-weight: 650; }

.version-by {
  grid-column: 1 / -1;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.editor-area {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  min-width: 0;
}

.editor-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}

.editor-title {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  font-weight: 650;
}

.editor-actions { display: flex; gap: var(--space-2); }

.editor {
  width: 100%;
  min-height: 380px;
  padding: var(--space-4);
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  font-size: 0.8125rem;
  line-height: 1.7;
  tab-size: 2;
  resize: vertical;
}

.editor:focus {
  outline: none;
  border-color: var(--ink);
  box-shadow: var(--focus-ring);
}

.editor[readonly] {
  background: var(--surface-sunk);
  color: var(--ink-soft);
}

/* ── 说明块 ── */
.hint {
  padding: var(--space-4);
  background: var(--surface);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
}

.hint-title {
  margin-bottom: var(--space-3);
  font-size: var(--text-sm);
  font-weight: 650;
}

.hint-code {
  margin: 0 0 var(--space-3);
  padding: var(--space-3);
  background: var(--surface-sunk);
  border-radius: var(--radius);
  font-size: 0.75rem;
  line-height: 1.7;
  overflow-x: auto;
}

.hint-note {
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--ink-soft);
}

.hint-note code {
  padding: 0.1em 0.3em;
  border-radius: 3px;
  background: var(--surface-sunk);
  font-family: var(--font-mono);
}

/* 空态：只有一句话的时候，用户不知道该点哪儿 */
.empty-state {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  align-items: flex-start;
}

.empty-state p { margin: 0; }
</style>
