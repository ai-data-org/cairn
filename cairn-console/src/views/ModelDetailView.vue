<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  api,
  type ConceptList,
  type ImpactReport,
  type LintResult,
  type ModelVersion,
  type PreviewResult,
} from '../api/admin'
import { ApiError, errorMessage } from '../api/http'

/**
 * 模型详情：版本列表 + 编辑器 + 体检 + 预览 + 发布。
 *
 * ## 为什么分成「草稿区」与「发布区」
 *
 * 草稿可以随便改、随便预览。发布是一个**破坏性动作** ——
 * 它切换所有查询用的配置。视觉上必须分开，否则会有人改完顺手点了发布。
 */
const props = defineProps<{ name: string }>()

const versions = ref<Omit<ModelVersion, 'doc'>[]>([])
const current = ref<ModelVersion | null>(null)
const doc = ref('')
const loading = ref(false)
const error = ref('')

/** 有未保存的改动。 */
const dirty = computed(() => current.value !== null && doc.value !== current.value.doc)

const saving = ref(false)
const saveError = ref('')
const saveOk = ref('')

const lintResult = ref<LintResult | null>(null)
const linting = ref(false)

const previewMetrics = ref('')
const previewGroupBy = ref('')
const previewDialect = ref('postgresql')
const previewResult = ref<PreviewResult | null>(null)
const previewing = ref(false)

const publishing = ref(false)
const publishError = ref('')
const showPublish = ref(false)
const publishNote = ref('')

/**
 * 影响面。打开发布弹窗时自动算。
 *
 * 三态必须分清：
 *   null            还没算出来
 *   available=false 做不了分析（没配审计等）—— **不能说成「无影响」**
 *   available=true  有结论，看 regressions
 */
const impact = ref<ImpactReport | null>(null)
const impactLoading = ref(false)
const impactError = ref('')

async function openPublish(): Promise<void> {
  showPublish.value = true
  publishNote.value = ''
  publishError.value = ''
  impact.value = null
  impactError.value = ''
  if (!current.value) return

  impactLoading.value = true
  try {
    impact.value = await api.impact(current.value.id)
  } catch (e: unknown) {
    // 算不出来不阻止发布，但要明确告知 —— 发布者得知道自己是在
    // 没有影响面信息的情况下做的决定
    impactError.value = errorMessage(e)
  } finally {
    impactLoading.value = false
  }
}

/** 有回归就不能「随手点」了 —— 需要额外确认。 */
const hasRegressions = computed(
  () => (impact.value?.regressionQueries ?? 0) > 0,
)

/**
 * 概念归属检查。
 *
 * 从当前文档里扒出所有 `concept: X` 声明，与生效本体比对。
 *
 * 为什么要做这个：字段声明了 `concept: Dept`，而本体里没有 Dept ——
 * 那是个**静默失效**：编译时 closureOf("Dept") 返回 {Dept}，
 * 展开等于没展开。用户以为「按部门筛选含子类型」，而实际没有。
 *
 * 「声明了但没生效」比「没声明」危险 —— 后者至少用户知道自己没配。
 */
const concepts = ref<ConceptList | null>(null)

/**
 * 从文档里解析出「dataset.field → concept」。
 *
 * 这是个**简化解析**：按行扫，跟踪当前 dataset 与当前 field。
 * 不做完整 YAML 解析 —— 前端没有带位置的 YAML 库，
 * 而完整解析成对象再序列化会丢注释（ADR-0015）。
 *
 * 它对格式有假设（块序列、固定的键序），但那正是配置台生成的格式。
 * 用户手写的怪异格式可能扫不准 —— 那时表单显示不全，
 * 但**手写 YAML 的方式仍然可用**，不会因此损坏文档。
 */
interface FieldConcept {
  dataset: string
  field: string
  concept: string | null
}

const fieldConcepts = computed<FieldConcept[]>(() => {
  const out: FieldConcept[] = []
  let ds: string | null = null
  let dsIndent = -1
  let fld: string | null = null
  let fldIndent = -1
  let pendingConcept: string | null = null

  const flush = () => {
    if (ds && fld) out.push({ dataset: ds, field: fld, concept: pendingConcept })
    fld = null
    pendingConcept = null
  }

  for (const raw of doc.value.split('\n')) {
    if (!raw.trim() || raw.trim().startsWith('#')) continue
    const indent = raw.length - raw.trimStart().length
    const line = raw.trim()

    // 退出 field 层
    if (fld && indent <= fldIndent) {
      flush()
    }
    // 退出 dataset 层
    if (ds && indent <= dsIndent) {
      flush()
      ds = null
      dsIndent = -1
    }

    const dsName = /^- name:\s*(\S+)/.exec(line)
    if (dsName && indent <= 4 && !fld) {
      ds = dsName[1]
      dsIndent = indent
      continue
    }
    const fName = /^- name:\s*(\S+)/.exec(line)
    if (ds && fName) {
      flush()
      fld = fName[1]
      fldIndent = indent
      continue
    }
    const c = /concept:\s*([A-Za-z_][A-Za-z0-9_]*)/.exec(line)
    if (c && fld) {
      pendingConcept = c[1]
    }
  }
  flush()
  return out
})

const declaredConcepts = computed(() => {
  const out = new Set<string>()
  const re = /concept:\s*([A-Za-z_][A-Za-z0-9_]*)/
  for (const line of doc.value.split('\n')) {
    const m = re.exec(line)
    if (m) out.add(m[1])
  }
  return [...out].sort()
})

const conceptProblems = computed(() => {
  if (!concepts.value) return []
  const known = new Set(concepts.value.concepts.map((c) => c.concept))
  return declaredConcepts.value
    .filter((c) => !known.has(c))
    .map((c) => ({
      concept: c,
      reason: concepts.value!.empty
        ? '没有生效的本体 —— 概念展开不会发生'
        : '本体里没有这个概念 —— 展开不会发生',
    }))
})

/** 正在改的字段（表单行 key）。用于防重复提交。 */
const conceptSaving = ref<string | null>(null)
const conceptError = ref('')

/**
 * 给某个字段设置概念。**改完填回编辑器，不自动保存。**
 *
 * 自动保存会让「点一下下拉」变成一次版本写入 ——
 * 而用户可能只是试试看下拉里有什么。
 */
async function setConcept(row: FieldConcept, concept: string): Promise<void> {
  if (!current.value || current.value.status !== 'DRAFT') return
  const key = row.dataset + '.' + row.field
  conceptSaving.value = key
  conceptError.value = ''
  try {
    const res = await api.editConcepts(current.value.id, [
      { dataset: row.dataset, field: row.field, concept: concept || null },
    ])
    doc.value = res.doc
    saveOk.value = concept
      ? `已改「${key}」的概念为 ${concept}，记得保存`
      : `已清除「${key}」的概念，记得保存`
  } catch (e: unknown) {
    conceptError.value = errorMessage(e)
  } finally {
    conceptSaving.value = null
  }
}

async function loadConcepts(): Promise<void> {
  try {
    concepts.value = await api.listConcepts()
  } catch {
    // 概念列表拉不到不影响编辑 —— 只是这检查不可用
    concepts.value = null
  }
}

/** 「我是谁」—— 现在没有登录，用一个可编辑的标识。审计与版本记录要它。 */
const actor = ref(localStorage.getItem('cairn.actor') || 'anonymous')
watch(actor, (v) => localStorage.setItem('cairn.actor', v))

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const res = await api.listVersions(props.name)
    versions.value = res.versions
    // 默认打开**已发布的版本**，不是草稿。
    //
    // 用户点进一个模型，想知道的是「现在生效的是什么」。
    // 打开草稿会让人以为发布的那份就是当前编辑器里看到的，
    // 而实际上两者可能差很远。草稿在左侧列表里单独点开。
    const published = res.versions.find((v) => v.status === 'PUBLISHED')
    const draft = res.versions.find((v) => v.status === 'DRAFT')
    const target = published ?? draft ?? res.versions[0]
    if (target) {
      await open(target.id)
    }
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

async function open(id: number): Promise<void> {
  try {
    const v = await api.getVersion(id)
    current.value = v
    doc.value = v.doc
    saveError.value = ''
    saveOk.value = ''
    lintResult.value = null
    previewResult.value = null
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
    const updated = await api.updateDraft(current.value.id, doc.value, current.value.rev, actor.value)
    // 用服务端返回的版本替换 —— rev 变了，下次保存要用新的
    current.value = updated
    doc.value = updated.doc
    saveOk.value = `已保存（rev ${updated.rev}）`
    const idx = versions.value.findIndex((v) => v.id === updated.id)
    if (idx >= 0) {
      // 列表项不含 doc（列表接口不返回大字段），只同步元数据
      const { doc: _omit, ...meta } = updated
      versions.value[idx] = meta
    }
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      saveError.value =
        '有人先改了这个版本。你的改动还在编辑器里 —— 复制出去，刷新页面拿到最新版本再粘贴。'
    } else if (e instanceof ApiError && e.status === 409) {
      saveError.value = errorMessage(e)
    } else if (e instanceof ApiError && e.status === 400) {
      // 校验失败：模型加载不了
      saveError.value = errorMessage(e)
    } else {
      saveError.value = errorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

/**
 * 新草稿的起始内容。空模型必须给模板 —— 空字符串会被后端拒绝，
 * 而用户看到的是「缺少字段：doc」，没告诉他该写什么。
 */
function initialModelDoc(): string {
  if (current.value?.doc) return current.value.doc
  if (doc.value.trim()) return doc.value
  return `version: "0.3.0.dev0"
name: ${props.name}
description: 把下面的示例换成你的表与指标
datasets:
  - name: orders
    source: your_schema.orders
    primary_key: [order_id]
    fields:
      - name: order_id
        expression: {sql: order_id}
      - name: amount
        expression: {sql: amount}
        datatype: Decimal
    metrics:
      - name: revenue
        expression: {sql: SUM(amount)}
        datatype: Decimal
`
}

async function newDraft(): Promise<void> {
  try {
    await api.createDraft(props.name, initialModelDoc(), actor.value)
    await load()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

async function lint(): Promise<void> {
  if (!current.value) return
  linting.value = true
  try {
    lintResult.value = await api.lint(current.value.id)
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    linting.value = false
  }
}

async function preview(): Promise<void> {
  if (!current.value) return
  previewing.value = true
  previewResult.value = null
  try {
    previewResult.value = await api.preview(
      current.value.id,
      splitCsv(previewMetrics.value),
      splitCsv(previewGroupBy.value),
      previewDialect.value,
    )
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    previewing.value = false
  }
}

async function doPublish(): Promise<void> {
  if (!current.value) return
  publishing.value = true
  publishError.value = ''
  try {
    await api.publish(current.value.id, actor.value, publishNote.value)
    showPublish.value = false
    publishNote.value = ''
    await load()
    saveOk.value = '已发布。所有后续查询将使用这个版本。'
  } catch (e: unknown) {
    publishError.value = errorMessage(e)
  } finally {
    publishing.value = false
  }
}

function splitCsv(s: string): string[] {
  return s.split(',').map((x) => x.trim()).filter(Boolean)
}

function statusTag(s: string): string {
  return s === 'PUBLISHED' ? 'tag-published' : s === 'DRAFT' ? 'tag-draft' : 'tag-archived'
}

function statusLabel(s: string): string {
  return s === 'PUBLISHED' ? '已发布' : s === 'DRAFT' ? '草稿' : '已归档'
}

/**
 * 取服务端配置的数据源方言，作为预览的默认值。
 *
 * 前端写死 postgresql 时，连 MySQL 的服务会预览出双引号 SQL ——
 * 贴进库里是语法错，看起来像引擎坏了。
 *
 * 取不到就保留原值（后端自己也有一份默认），不因为这里失败而挡住页面。
 */
async function loadMeta(): Promise<void> {
  try {
    const m = await api.meta()
    if (m?.dialect) previewDialect.value = m.dialect
  } catch {
    /* 代理没配也会走到这 —— 不是用户的问题，静默保留默认值 */
  }
}

onMounted(() => {
  load()
  loadConcepts()
  loadMeta()
})
watch(() => props.name, load)
watch(() => current.value?.id, () => {
  // 切版本时概念可能变（草稿里可能声明了新概念）
  loadConcepts()
})
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <p class="crumb"><RouterLink to="/models">模型</RouterLink> / {{ name }}</p>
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
      <!-- 左：版本 -->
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

      <!-- 右：编辑器与操作 -->
      <div v-if="current" class="editor-area">
        <div class="editor-head">
          <div class="editor-title">
            <span class="mono">v{{ current.versionNo }}</span>
            <span class="tag" :class="statusTag(current.status)">{{ statusLabel(current.status) }}</span>
            <span v-if="dirty" class="tag tag-danger">未保存</span>
          </div>
          <div class="editor-actions">
            <button
              class="btn btn-quiet btn-sm"
              type="button"
              :disabled="linting"
              @click="lint"
            >
              {{ linting ? '体检中…' : '体检' }}
            </button>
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
              @click="openPublish"
            >
              发布
            </button>
          </div>
        </div>

        <p v-if="saveError" class="note note-danger" role="alert">{{ saveError }}</p>
        <p v-if="saveOk" class="note note-ok">{{ saveOk }}</p>
        <p v-if="current.status !== 'DRAFT'" class="note">
          这个版本是{{ statusLabel(current.status) }}状态，<strong>不可修改</strong>。
          要改内容请新建一个草稿。
        </p>

        <!-- 体检结果 -->
        <div v-if="lintResult" class="panel">
          <h3 class="panel-title">体检</h3>
          <p v-if="lintResult.loadError" class="note note-danger">
            模型无法加载：{{ lintResult.loadError }}
          </p>
          <p v-else-if="lintResult.ok" class="note note-ok">
            没有会让查询被拒的问题。
          </p>
          <template v-else>
            <p class="note note-warn">
              发现 {{ lintResult.findings.length }} 处问题。发布后依赖这些关系的查询会被拒绝。
            </p>
            <ul class="findings">
              <li v-for="(f, i) in lintResult.findings" :key="i">
                <b class="mono">{{ f.relationship }}</b>
                <p>{{ f.problem }}</p>
                <p v-if="f.suggested" class="suggestion">建议：{{ f.suggested }}</p>
              </li>
            </ul>
          </template>
        </div>

        <!-- 编辑器 -->
        <textarea
          v-model="doc"
          class="editor mono"
          spellcheck="false"
          :readonly="current.status !== 'DRAFT'"
          aria-label="Ossie 模型文档"
        />

        <!-- 概念归属：表单编辑 -->
        <section class="panel" aria-label="概念归属">
          <h3 class="panel-title">
            概念归属
            <span class="panel-sub">
              选了概念 → 按它筛选时自动含子概念
            </span>
          </h3>

          <p v-if="!concepts" class="note note-warn">
            拉不到概念列表，无法选择概念。可以继续用手写 YAML 的方式配置。
          </p>
          <p v-else-if="concepts.empty" class="note note-warn">
            <strong>还没有生效的本体。</strong>
            先去「本体」页建一个并发布，这里才能选概念。
            现在手写的概念声明不会生效。
          </p>

          <p v-if="conceptError" class="note note-danger" role="alert">{{ conceptError }}</p>

          <template v-if="fieldConcepts.length > 0">
            <p v-if="conceptProblems.length > 0" class="note note-warn">
              <strong>{{ conceptProblems.length }} 个概念不会生效。</strong>
              声明了但当前本体里没有 —— 按这些概念筛选时<strong>不会</strong>包含子概念。
            </p>

            <div class="concept-table">
              <div class="concept-row concept-head">
                <span>字段</span>
                <span>概念</span>
                <span />
              </div>
              <div
                v-for="row in fieldConcepts"
                :key="row.dataset + '.' + row.field"
                class="concept-row"
                :class="{ bad: row.concept && !concepts?.concepts.some((c) => c.concept === row.concept) }"
              >
                <code class="mono concept-field" :title="row.dataset + '.' + row.field">
                  {{ row.dataset }}.{{ row.field }}
                </code>
                <select
                  class="input concept-select"
                  :value="row.concept ?? ''"
                  :disabled="current.status !== 'DRAFT' || conceptSaving === row.dataset + '.' + row.field"
                  :aria-label="`${row.dataset}.${row.field} 的概念`"
                  @change="setConcept(row, ($event.target as HTMLSelectElement).value)"
                >
                  <option value="">（无）</option>
                  <option v-for="c in concepts?.concepts ?? []" :key="c.concept" :value="c.concept">
                    {{ c.concept }}{{ c.children.length ? `（含 ${c.children.length} 个子概念）` : '' }}
                  </option>
                  <!-- 当前值不在本体里时也要显示 —— 否则下拉会静默跳回「无」 -->
                  <option
                    v-if="row.concept && !concepts?.concepts.some((c) => c.concept === row.concept)"
                    :value="row.concept"
                  >
                    {{ row.concept }}（本体里没有）
                  </option>
                </select>
                <span class="concept-state">
                  <span v-if="conceptSaving === row.dataset + '.' + row.field" class="dim">改…</span>
                  <span
                    v-else-if="row.concept && !concepts?.concepts.some((c) => c.concept === row.concept)"
                    class="concept-bad"
                  >不生效</span>
                  <span v-else-if="row.concept" class="concept-ok">生效</span>
                </span>
              </div>
            </div>

            <p class="concept-note">
              改动只更新编辑器里的内容，<strong>需要点保存</strong>才写入版本。
            </p>
          </template>

          <p v-else class="note">
            这个模型没有可识别的字段。用「数据集 → 字段」的块格式书写时这里才会列出来。
          </p>
        </section>

        <!-- 预览 -->
        <div class="panel">
          <h3 class="panel-title">
            预览
            <span class="panel-sub">只生成 SQL，<strong>不执行、不返回数据</strong></span>
          </h3>
          <div class="preview-form">
            <label class="field">
              <span class="label">指标（逗号分隔）</span>
              <input v-model="previewMetrics" class="input mono" placeholder="revenue" />
            </label>
            <label class="field">
              <span class="label">分组（逗号分隔）</span>
              <input v-model="previewGroupBy" class="input mono" placeholder="customers.region" />
            </label>
            <label class="field">
              <span class="label">方言</span>
              <select v-model="previewDialect" class="input">
                <option value="postgresql">PostgreSQL</option>
                <option value="mysql">MySQL</option>
                <option value="doris">Doris</option>
              </select>
            </label>
            <button
              class="btn btn-quiet"
              type="button"
              :disabled="previewing || !previewMetrics.trim()"
              @click="preview"
            >
              {{ previewing ? '编译中…' : '编译' }}
            </button>
          </div>

          <div v-if="previewResult" class="preview-result">
            <p v-if="previewResult.status === 'compiled'" class="note note-ok">
              编译成功。下面是可以执行的 SQL —— 用它验证配置对不对，但数据不会返回。
            </p>
            <pre v-if="previewResult.sql" class="sql mono">{{ previewResult.sql }}</pre>

            <template v-if="previewResult.status === 'rejected'">
              <p class="note note-warn">会被拒绝：{{ previewResult.reason }}</p>
              <ul class="findings">
                <li v-for="(d, i) in previewResult.diagnostics" :key="i">{{ d }}</li>
              </ul>
            </template>

            <p v-if="previewResult.status === 'invalid'" class="note note-danger">
              模型无法加载：{{ previewResult.message }}
            </p>
            <p class="preview-note">{{ previewResult.note }}</p>
          </div>
        </div>
      </div>

      <div v-else class="note">这个模型还没有任何版本。</div>
    </div>

    <!-- 发布确认 -->
    <div v-if="showPublish" class="modal-mask" @click.self="showPublish = false">
      <div class="modal" role="dialog" aria-modal="true" aria-label="发布版本">
        <h2 class="modal-title">发布 v{{ current?.versionNo }}</h2>
        <div class="publish-warning">
          <p><strong>这会让所有后续查询改用这个版本。</strong></p>
          <p>
            如果这个版本有问题（比如少了一条关系的基数），
            原本能查的请求会开始被拒绝。
          </p>
        </div>

        <!-- 影响面：打开弹窗就算 -->
        <section class="impact" aria-label="发布影响面">
          <h3 class="impact-title">
            影响面
            <span v-if="impact?.available && impact.days" class="impact-scope">
              最近 {{ impact.days }} 天
            </span>
          </h3>

          <p v-if="impactLoading" class="note">正在用历史查询回放这个版本…</p>

          <p v-else-if="impactError" class="note note-warn">
            影响面分析失败：{{ impactError }} —— 你是在没有影响面信息的情况下发布的。
          </p>

          <!-- 做不了分析。必须与「无影响」区分 -->
          <p v-else-if="impact && !impact.available" class="note note-warn">
            <strong>无法分析影响面。</strong>{{ impact.reason }}
            <br />
            这不代表「没有影响」，只代表查不出来。发布前请自行确认。
          </p>

          <p v-else-if="impact && impact.samples === 0" class="note">
            最近这段时间没有可回放的历史查询 —— 无法判断影响。
          </p>

          <template v-else-if="impact && impact.available">
            <p v-if="impact.stale" class="note">
              这是首次发布，没有旧版本可对照。下面的结论只反映新版本能否编译。
            </p>

            <!-- 有回归：这是最重要的信息 -->
            <div v-if="hasRegressions" class="impact-block impact-bad">
              <p class="impact-head">
                <strong>{{ impact.regressionQueries }} 次查询会开始被拒绝</strong>
                <span class="impact-sub">
                  共回放 {{ impact.samples }} 条
                  <template v-if="impact.skipped">
                    · 跳过 {{ impact.skipped }} 条（配置已变，不代表当前行为）
                  </template>
                </span>
              </p>
              <ul class="impact-list">
                <li v-for="(r, i) in impact.regressions" :key="i">
                  <code class="mono">{{ r.shape }}</code>
                  <span class="impact-count">×{{ r.count }}</span>
                  <span class="tag tag-danger">{{ r.reason }}</span>
                  <p class="impact-detail">{{ r.detail }}</p>
                </li>
              </ul>
            </div>

            <p v-else class="note note-ok">
              没有查询会因这次发布被拒绝（回放 {{ impact.samples }} 条）。
            </p>

            <!-- 修复：证明改动是正向的 -->
            <div v-if="impact.fixQueries" class="impact-block impact-good">
              <p class="impact-head">
                <strong>{{ impact.fixQueries }} 次原本被拒的查询会变得可查</strong>
              </p>
              <ul class="impact-list">
                <li v-for="(f, i) in impact.fixes" :key="i">
                  <code class="mono">{{ f.shape }}</code>
                  <span class="impact-count">×{{ f.count }}</span>
                </li>
              </ul>
            </div>
            <p v-if="impact.unchanged" class="impact-tail">
              其余 {{ impact.unchanged }} 条行为不变。
            </p>
          </template>
        </section>
        <label class="field">
          <span class="label">发布说明（可选）</span>
          <input v-model="publishNote" class="input" placeholder="补充了 products 表的关联" />
        </label>
        <p v-if="publishError" class="note note-danger" role="alert">{{ publishError }}</p>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="showPublish = false">取消</button>
          <button
            class="btn btn-publish"
            type="button"
            :disabled="publishing || impactLoading"
            @click="doPublish"
          >
            {{ publishing ? '发布中…'
              : hasRegressions ? `确认发布（${impact?.regressionQueries} 次查询会失败）`
              : '确认发布' }}
          </button>
        </div>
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

.crumb a {
  color: var(--ink-soft);
  text-decoration: none;
}

.crumb a:hover { color: var(--ink); }

.actor {
  width: 180px;
  flex-shrink: 0;
}

.layout {
  display: grid;
  grid-template-columns: 200px minmax(0, 1fr);
  gap: var(--space-5);
  align-items: start;
}

@media (max-width: 860px) {
  .layout { grid-template-columns: minmax(0, 1fr); }
}

/* ── 版本列表 ── */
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

.version.active {
  background: var(--accent-soft);
  color: var(--ink);
}

.version-no { font-weight: 650; }

.version-by {
  grid-column: 1 / -1;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

/* ── 编辑器区 ── */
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

.editor-actions {
  display: flex;
  gap: var(--space-2);
}

.editor {
  width: 100%;
  min-height: 420px;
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

/* ── 面板 ── */
.panel {
  padding: var(--space-4);
  background: var(--surface);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
}

.panel-title {
  margin-bottom: var(--space-3);
  font-size: var(--text-base);
  font-weight: 650;
}

.panel-sub {
  margin-left: var(--space-2);
  font-size: var(--text-xs);
  font-weight: 400;
  color: var(--ink-faint);
}

.findings {
  margin: var(--space-3) 0 0;
  padding-left: 1.2em;
  font-size: var(--text-sm);
  line-height: 1.6;
}

.findings li { margin-bottom: var(--space-3); }
.findings b { color: var(--ink); }

.suggestion {
  margin-top: 2px;
  color: var(--ink-soft);
  font-size: var(--text-xs);
}

/* ── 概念归属表单 ──
 * 核心是**把「声明了但不生效」标出来** —— 那是静默失效：
 * 用户以为筛选会含子类型，而实际没有。
 */
.concept-table {
  margin-top: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
}

.concept-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 240px 48px;
  gap: var(--space-3);
  align-items: center;
  padding: var(--space-2) var(--space-3);
  border-top: 1px solid var(--line);
}

.concept-row:first-child { border-top: none; }

.concept-head {
  background: var(--surface-sunk);
  font-size: 0.625rem;
  font-weight: 650;
  letter-spacing: 0.07em;
  color: var(--ink-faint);
  text-transform: uppercase;
}

.concept-field {
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  color: var(--ink-soft);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.concept-select {
  font-size: var(--text-xs);
  padding: 0.35em 0.5em;
}

.concept-state {
  font-size: 0.65rem;
  text-align: right;
}

.concept-ok { color: var(--ok-ink); }

/* 声明了但不生效 —— 用危险色。它看起来正常但实际没起作用。 */
.concept-bad {
  color: var(--danger-ink);
  font-weight: 600;
}

.concept-row.bad .concept-select {
  border-color: var(--danger);
  background: var(--danger-soft);
}

.concept-note {
  margin-top: var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.dim { color: var(--ink-faint); }

@media (max-width: 640px) {
  .concept-row {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-2);
  }

  .concept-head { display: none; }

  .concept-state { text-align: left; }
}

/* ── 预览 ── */
.preview-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: var(--space-3);
  align-items: end;
}

.preview-result { margin-top: var(--space-4); }

.sql {
  overflow-x: auto;
  margin: var(--space-2) 0 0;
  padding: var(--space-3);
  background: var(--ink);
  color: #e8e2d8;
  border-radius: var(--radius);
  font-size: 0.78rem;
  line-height: 1.7;
  white-space: pre;
}

.preview-note {
  margin-top: var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

/* ── 影响面 ──
 * 这块的核心不是好看，是**不让「不知道」看起来像「没事」**。
 * 三种状态用三种视觉：
 *   做不了分析 → 警示色（等同警告）
 *   有回归     → 危险色 + 具体条目
 *   没有回归   → 绿色确认
 */
.impact {
  margin-top: var(--space-4);
  padding-top: var(--space-4);
  /* 与下面的「发布说明」拉开距离 —— 上一版它们挤在一起，
     看起来像同一块内容的一部分 */
  padding-bottom: var(--space-3);
  margin-bottom: var(--space-2);
  border-top: 1px solid var(--line);
  border-bottom: 1px solid var(--line);
}

.impact-title {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
  font-size: var(--text-sm);
  font-weight: 650;
}

.impact-scope {
  font-size: var(--text-xs);
  font-weight: 400;
  color: var(--ink-faint);
}

.impact-block {
  padding: var(--space-3) var(--space-4);
  margin-bottom: var(--space-3);
  border-radius: var(--radius);
}

/* 有回归：用危险色。这是发布者最该停下来看一眼的地方。 */
.impact-bad {
  background: var(--danger-soft);
  color: var(--danger-ink);
}

/* 修复：用绿色。它证明这次改动是正向的 —— 只报坏消息会让人以为
   每次发布都是坏事。 */
.impact-good {
  background: var(--ok-soft);
  color: var(--ok-ink);
}

.impact-head {
  margin: 0 0 var(--space-2);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.impact-sub {
  display: block;
  margin-top: var(--space-1);
  font-size: var(--text-xs);
  opacity: 0.8;
}

/* 「其余 N 条不变」这类收尾行：与上面的块拉开，但不喧宾夺主 */
.impact-tail {
  margin: 0 0 var(--space-3);
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.impact-list {
  margin: 0;
  padding: 0;
  list-style: none;
  font-size: var(--text-xs);
}

.impact-list li {
  padding: var(--space-2) 0;
  border-top: 1px solid rgba(0, 0, 0, 0.06);
}

.impact-list li:first-child { border-top: none; }

.impact-list code {
  font-family: var(--font-mono);
  font-size: 0.95em;
}

.impact-count {
  margin-left: var(--space-2);
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.impact-list .tag {
  margin-left: var(--space-2);
}

.impact-detail {
  margin: var(--space-1) 0 0;
  opacity: 0.85;
  line-height: 1.55;
}

/* ── 发布警告 ── */
.publish-warning {
  padding: var(--space-3) var(--space-4);
  margin-bottom: var(--space-4);
  background: var(--warn-soft);
  color: var(--warn-ink);
  border-radius: var(--radius);
  font-size: var(--text-sm);
  line-height: 1.7;
}

.publish-warning p + p { margin-top: var(--space-2); }
</style>
