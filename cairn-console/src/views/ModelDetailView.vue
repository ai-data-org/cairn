<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  api,
  type ConceptList,
  type ImpactReport,
  type LintResult,
  type ModelStructure,
  type ModelVersion,
  type PreviewResult,
} from '../api/admin'
import { ApiError, errorMessage } from '../api/http'
import { can, currentIdentity, isAuthenticated, isIamEnabled } from '../composables/useSession'
import { P } from '../permissions'

/**
 * 模型详情：版本列表 + 编辑器 + 体检 + 预览 + 发布。
 *
 * ## 为什么分成「草稿区」与「发布区」
 *
 * 草稿可以随便改、随便预览。发布是一个**破坏性动作** ——
 * 它切换所有查询用的配置。视觉上必须分开，否则会有人改完顺手点了发布。
 *
 * ## 表单 / YAML 双模式（ADR-0021）
 *
 * 与本体页同一套模式。表单编辑数据集 / 字段 / 关系；顶层指标这一版
 * 只读展示（后端会原样保留，不会因为表单没提交而删掉）。
 *
 * 表单**不碰概念归属** —— 它有自己的编辑入口（下拉 + 专门端点，ADR-0015），
 * 这里只把当前概念只读显示出来。
 */
const props = defineProps<{ name: string }>()

/** 编辑模型（新草稿 / 保存 / 发布 / 概念归属）。没有权限时页面只读。 */
const canEdit = computed(() => can(P.ACTION_MODEL_EDIT))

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

// ── 表单模式（ADR-0021）──
const mode = ref<'form' | 'yaml'>('form')
const formAvailable = ref(true)
const structure = ref<ModelStructure | null>(null)
const formLoading = ref(false)
const formError = ref('')
const formDirty = ref(false)
/**
 * 表单的基准文档：表单是从哪一版 YAML 生成的。
 *
 * 守卫「YAML 被手改过」不能拿**版本原文**比 —— 写回一次之后编辑器里的
 * 内容本来就与原文不同，拿原文比对会让第二次写回永远报「YAML 已被改过」，
 * 用户被锁死在第一次写回之后（实测踩到：改回层级值再写回，报错）。
 *
 * 所以基准随每次写回更新：它回答的是「自表单最后一次读写以来，
 * 编辑器里的 YAML 有没有被手工改过」。
 */
const formBaseDoc = ref('')
/** 展开编辑的是哪个数据集（索引）。null = 都在折叠状态。 */
const expandedDataset = ref<number | null>(null)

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
    // 兼容流式写法 `data: {concept: 华东大区}` 与块式 `concept: X`；
    // 概念名可能含中文，不能只认 [A-Za-z_]。
    const c = /concept:\s*([^\s,}]+)/.exec(line)
    if (c && fld) {
      pendingConcept = c[1].replace(/^["']|["']$/g, '')
    }
  }
  flush()
  return out
})

const declaredConcepts = computed(() => {
  const out = new Set<string>()
  const re = /concept:\s*([^\s,}]+)/
  for (const line of doc.value.split('\n')) {
    const m = re.exec(line)
    if (m) out.add(m[1].replace(/^["']|["']$/g, ''))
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
    // 概念编辑同样是服务端改写的产物，不是「手改 YAML」——
    // 不更新基准的话，改完概念再写回表单会被守卫拦住。
    formBaseDoc.value = res.doc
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

/**
 * 「我是谁」—— IAM 登录时以登录用户名为准（服务端同样强制），
 * 只有旧的未登录模式才用本地可编辑标识。审计与版本记录要它。
 */
const actor = ref(
  localStorage.getItem('cairn.actor')
    || currentIdentity.value?.username
    || 'anonymous',
)
watch(actor, (v) => localStorage.setItem('cairn.actor', v))
/** IAM 已认证时操作人不可自填，只显示登录身份。 */
const iamActor = computed(() =>
  isIamEnabled.value && isAuthenticated.value
    ? (currentIdentity.value?.username ?? actor.value)
    : null,
)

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
    expandedDataset.value = null
    await loadForm()
    // 打开版本时就把预览框填上一个真实指标。
    //
    // 不填的话「编译」一直是灰的 —— 用户以为按钮坏了，实际上是
    // 「没填指标」。示例按钮在那儿，但没人愿意先点它才知道能点。
    // 这里填的是**当前文档里真实存在的指标**，所以一定编译得过。
    if (!previewMetrics.value.trim()) {
      fillPreviewSample()
    }
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

/**
 * 拉结构化内容，填进表单。
 *
 * 失败时留在 YAML 模式并说明原因 —— 文档解析不了是「这份文档不能用表单」，
 * 不是页面坏了。用户仍能编辑。
 */
async function loadForm(): Promise<void> {
  if (!current.value) return
  formLoading.value = true
  formError.value = ''
  try {
    structure.value = await api.modelStructure(current.value.id)
    formAvailable.value = true
    formDirty.value = false
    formBaseDoc.value = doc.value
    mode.value = 'form'
  } catch (e: unknown) {
    formAvailable.value = false
    structure.value = null
    mode.value = 'yaml'
    formError.value = errorMessage(e)
  } finally {
    formLoading.value = false
  }
}

function touchForm(): void {
  formDirty.value = true
}

function addDataset(): void {
  if (!structure.value) return
  structure.value.datasets = [...structure.value.datasets, {
    name: '', source: '', primaryKey: [], fields: [],
  }]
  expandedDataset.value = structure.value.datasets.length - 1
  touchForm()
}

function removeDataset(index: number): void {
  if (!structure.value) return
  const target = structure.value.datasets[index]
  // 被关系引用的数据集不能直接删 —— 会留下悬空的关系端点，
  // 模型自己就加载不了。提示用户先删关系。
  const rels = structure.value.relationships
    .filter((r) => r.from === target.name || r.to === target.name)
    .map((r) => r.name)
  if (rels.length > 0) {
    formError.value = `数据集「${target.name}」被关系 ${rels.join('、')} 引用，`
      + `请先删掉那些关系。`
    return
  }
  structure.value.datasets = structure.value.datasets.filter((_, i) => i !== index)
  formError.value = ''
  touchForm()
}

function addField(dsIndex: number): void {
  if (!structure.value) return
  const ds = structure.value.datasets[dsIndex]
  ds.fields = [...ds.fields, { name: '', sql: '', datatype: '', isTime: false }]
  touchForm()
}

function removeField(dsIndex: number): void {
  if (!structure.value) return
  const ds = structure.value.datasets[dsIndex]
  // 至少留一个字段 —— 没有字段的数据集不能用
  if (ds.fields.length <= 1) {
    formError.value = `数据集「${ds.name}」至少要有一个字段。`
    return
  }
  formError.value = ''
  ds.fields = ds.fields.slice(0, -1)
  touchForm()
}

function addRelationship(): void {
  if (!structure.value) return
  structure.value.relationships = [...structure.value.relationships, {
    name: '', from: '', to: '', fromColumns: [], toColumns: [],
  }]
  touchForm()
}

function removeRelationship(index: number): void {
  if (!structure.value) return
  structure.value.relationships = structure.value.relationships
    .filter((_, i) => i !== index)
  touchForm()
}

/** 主键 / 连接列用逗号分隔的输入框编辑。 */
function setList(target: { primaryKey?: string[]; fromColumns?: string[]; toColumns?: string[] },
                 key: 'primaryKey' | 'fromColumns' | 'toColumns',
                 raw: string): void {
  const vals = raw.split(',').map((s) => s.trim()).filter((s) => s !== '')
  target[key] = vals
  touchForm()
}

/**
 * 表单基准与编辑器里的 YAML 不一致 —— 用户切到表单后又在 YAML 改过。
 *
 * <p>此时写回会覆盖那些改动，所以拦下来。但**必须有出路**：
 * 提示里说了「请先保存…或撤销它们」，那就得有一个真能点的撤销入口。
 * 没有入口的话，用户只能离开页面再回来 —— 那等于丢失判断依据。
 */
const yamlAheadOfForm = computed(
  () => current.value?.status === 'DRAFT' && doc.value !== formBaseDoc.value,
)

/** 放弃 YAML 里未写回的改动，按库里的版本重新载入表单。 */
async function discardYamlEdits(): Promise<void> {
  if (!current.value) return
  formError.value = ''
  try {
    const v = await api.getVersion(current.value.id)
    doc.value = v.doc
    current.value = v
    await loadForm()
  } catch (e: unknown) {
    formError.value = errorMessage(e)
  }
}

/**
 * 用表单内容生成新文档。**不保存**。
 *
 * 与本体页一致：返回改好的 doc 填进编辑器，用户还要点保存。
 */
async function applyForm(): Promise<void> {
  if (!current.value || !structure.value) return
  formError.value = ''

  // 表单是从服务端那份 doc 解析出来的。若用户切到表单后又在 YAML 改过，
  // 以旧 doc 为基准会覆盖那些改动 —— 要求用户先决定留哪一份。
  if (doc.value !== formBaseDoc.value) {
    formError.value = '编辑器里的 YAML 在上次表单读写之后被改过。'
      + '直接写回会覆盖你刚才在 YAML 里的改动 —— '
      + '请先保存这些改动并重新载入表单，或撤销它们再写回。'
    return
  }

  try {
    const res = await api.saveModelStructure(
      current.value.id, current.value.rev, {
        name: structure.value.name,
        description: structure.value.description,
        datasets: structure.value.datasets,
        relationships: structure.value.relationships,
      })
    doc.value = res.doc
    // 基准跟上：写回之后编辑器里的内容就是表单的产物，不是「手改」
    formBaseDoc.value = res.doc
    formDirty.value = false
    if (res.problem) {
      formError.value = `已写回编辑器，但现在还不能保存：${res.problem}`
      saveOk.value = ''
    } else {
      saveOk.value = '已把表单改动写进编辑器 —— 检查后点「保存」才会写入版本。'
    }
  } catch (e: unknown) {
    formError.value = errorMessage(e)
  }
}

async function save(): Promise<void> {
  if (!current.value) return
  saving.value = true
  saveError.value = ''
  saveOk.value = ''
  try {
    const updated = await api.updateDraft(current.value.id, doc.value, current.value.rev, iamActor.value || actor.value)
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
    // 表单要与新原文同步 —— 否则下次写回会用旧 rev 撞 409，
    // 或者拿旧结构覆盖新内容。
    formDirty.value = false
    await loadForm()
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
  // 模板刻意带行内注释：**发布时会校验表是否存在**（见 TableExistenceCheck），
  // 而 source 写的是占位符。不提示的话新用户第一次发布会撞
  // missing_table，虽然提示是对的，但那是「一上来就被拒」的观感。
  return `version: "0.3.0.dev0"
name: ${props.name}
description: 把下面的示例换成你的表与指标

datasets:
  - name: orders
    # ↓ 必须改成你的真实表。发布时会查这个表存不存在，
    #   不改的话发布会被拒（missing_table）。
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
    // 新建的草稿要**立刻打开** —— 用户点「新草稿」是为了马上开始编辑它，
    // 而 load() 的默认行为是打开已发布版本。不显式切过去，用户会看到
    // 左边多了一个「草稿」、右边还是旧内容，以为没建成。
    const created = await api.createDraft(props.name, initialModelDoc(), iamActor.value || actor.value)
    await load()
    await open(created.id)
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

/**
 * 用示例填预览框。
 *
 * 从**当前模型的真实指标**里挑一个 —— 写死 `revenue` 的话，
 * 用户用的是别的模型时会立刻被拒（UNKNOWN_REFERENCE），
 * 而那个错误会被当成「预览坏了」。
 */
function fillPreviewSample(): void {
  // 优先用表单里读到的指标 —— 那是后端解析出来的，一定存在。
  const fromForm = structure.value?.metrics?.[0]?.name
    ?? structure.value?.datasets?.flatMap((d) => d.metrics ?? [])?.[0]?.name
  if (fromForm) {
    previewMetrics.value = fromForm
    previewGroupBy.value = ''
    return
  }
  // 表单没加载（当前停在 YAML 模式）时，结构是 null —— 那就从原文里
  // 扫一个指标名。不这么做的话，按钮在 YAML 模式下就是个死按钮。
  const m = /-\s*name:\s*([a-zA-Z_][\w]*)\s*\n(?:[\s\S]{0,200}?)expression:\s*\{[^}]*\b(?:SUM|COUNT|AVG|MAX|MIN)\s*\(/.exec(doc.value)
  previewMetrics.value = m ? m[1] : ''
  previewGroupBy.value = ''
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
  publishMissingTables.value = []
  try {
    const r = await api.publish(current.value.id, iamActor.value || actor.value, publishNote.value)
    showPublish.value = false
    publishNote.value = ''
    await load()
    // 校验可能被跳过（没配业务库）—— 那要告诉用户「没验」，不能让他以为验过了
    const tc = r.tableCheck
    if (tc?.skipped) {
      saveOk.value = '已发布，但**没有**校验表是否存在（' + (tc.reason ?? '')
        + '）。发布后请自己确认 source 指向的表真实存在。'
    } else {
      saveOk.value = '已发布，所有后续查询将使用这个版本。表存在性已校验。'
    }
  } catch (e: unknown) {
    if (e instanceof ApiError && e.code === 'missing_table') {
      // 402 的 details 里有具体哪几张表 —— 只说「表不存在」用户没法修
      const missing = (e.details as { missing?: Array<{ dataset: string; source: string }> })
      publishMissingTables.value = missing?.missing ?? []
      publishError.value = e.message
    } else {
      publishError.value = errorMessage(e)
    }
  } finally {
    publishing.value = false
  }
}

/** 发布被拒时缺的表。空数组 = 没有这个问题。 */
const publishMissingTables = ref<Array<{ dataset: string; source: string }>>([])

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
      <div class="head-actions">
        <!-- 血缘独立一页：它答「改这个会影响谁」，是编辑时最常问的另一个问题 -->
        <RouterLink class="btn btn-quiet btn-sm" :to="`/models/${name}/lineage`">
          血缘
        </RouterLink>
        <!-- 试查：编辑时最常问的第三个问题是「这么配能查出来吗」。
             带 ?model= 让试查页直接选中当前模型。 -->
        <RouterLink class="btn btn-quiet btn-sm" :to="`/try?model=${name}`">
          试查
        </RouterLink>
        <label class="actor field">
          <span class="label">操作人</span>
          <input v-if="!iamActor" v-model="actor" class="input" aria-label="操作人" />
          <span v-else class="identity-chip mono" aria-label="操作人">{{ iamActor }}</span>
        </label>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <div v-else class="detail-layout">
      <!-- 左：版本 -->
      <aside class="versions" aria-label="版本列表">
        <div class="versions-head">
          <span class="label">版本</span>
          <button v-if="canEdit" class="btn btn-quiet btn-sm" type="button" @click="newDraft">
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
          <span class="version-by" :title="v.updatedBy || v.createdBy || ''">
            {{ v.updatedBy || v.createdBy || '—' }}
          </span>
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
              v-if="canEdit"
              class="btn btn-primary btn-sm"
              type="button"
              :disabled="saving || !dirty || current.status !== 'DRAFT'"
              @click="save"
            >
              {{ saving ? '保存中…' : '保存' }}
            </button>
            <!-- 有未保存的改动时禁止发布：发布会取库里的版本，
                 当前编辑器内容不会进去 —— 用户会以为改的内容发出去了。 -->
            <button
              v-if="current.status === 'DRAFT' && canEdit"
              class="btn btn-publish btn-sm"
              type="button"
              :disabled="publishing || dirty"
              :title="dirty ? '先保存再发布' : '发布后查询端才能用这个模型'"
              @click="openPublish"
            >
              {{ publishing ? '发布中…' : '发布' }}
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

        <!-- 模式切换（ADR-0021） -->
        <div v-if="current.status === 'DRAFT'" class="mode-bar" role="tablist"
          aria-label="编辑模式">
          <button type="button" role="tab" class="mode-btn"
            :class="{ 'mode-active': mode === 'form' }"
            :aria-selected="mode === 'form'"
            :disabled="!formAvailable"
            :title="formAvailable ? '' : '这份文档无法用表单编辑，请用 YAML 修正'"
            @click="mode = 'form'">
            表单
          </button>
          <button type="button" role="tab" class="mode-btn"
            :class="{ 'mode-active': mode === 'yaml' }"
            :aria-selected="mode === 'yaml'"
            @click="mode = 'yaml'">
            YAML
          </button>
          <span v-if="mode === 'yaml'" class="mode-hint">
            行间注释与表单未覆盖的字段在这里编辑。
            <strong>用表单写回会重排格式并丢注释</strong> —— 需要注释就留在 YAML 模式。
          </span>
          <span v-else-if="formDirty" class="mode-hint mode-dirty">
            表单有未写回的改动 —— 点「写回编辑器」。
          </span>
        </div>

        <!-- 切回表单时就要看见「YAML 比表单新」这件事，而不是等点写回才报错。
             提示里承诺了「撤销」，所以撤销按钮必须就在旁边。 -->
        <p v-if="mode === 'form' && yamlAheadOfForm" class="note note-warn">
          <strong>编辑器里的 YAML 比表单新。</strong>
          表单是照着上一次的原文解析的 —— 现在写回会把 YAML 里的改动覆盖掉。
          <button class="btn btn-quiet btn-sm" type="button" @click="discardYamlEdits">
            放弃 YAML 里的改动，重新载入表单
          </button>
        </p>

        <!-- 表单模式 -->
        <section v-if="mode === 'form' && current.status === 'DRAFT'" class="panel"
          aria-label="模型表单">
          <p v-if="formLoading" class="note">正在解析文档…</p>
          <p v-else-if="formError" class="note note-danger" role="alert">{{ formError }}</p>

          <template v-else-if="structure">
            <p v-if="structure.unsupported.length > 0" class="note note-warn">
              <strong>这些字段只能去 YAML 模式改：</strong>
              <code v-for="u in structure.unsupported" :key="u" class="code-inline">{{ u }}</code>
              <br />
              它们会原样保留在文档里，表单不会动。
            </p>

            <div class="model-meta">
              <label class="field">
                <span class="label">模型名</span>
                <input v-model="structure.name" class="input mono" @input="touchForm" />
              </label>
              <label class="field">
                <span class="label">说明</span>
                <input v-model="structure.description" class="input" @input="touchForm" />
              </label>
            </div>

            <!-- 数据集 -->
            <h4 class="form-section">数据集</h4>
            <div v-for="(ds, di) in structure.datasets" :key="di" class="ds-card">
              <div class="ds-head">
                <input v-model="ds.name" class="input mono ds-name"
                  placeholder="数据集名" @input="touchForm" />
                <input v-model="ds.source" class="input mono ds-source"
                  placeholder="物理来源，如 dw.orders" @input="touchForm" />
                <button class="btn btn-quiet btn-sm" type="button"
                  @click="expandedDataset = expandedDataset === di ? null : di">
                  {{ expandedDataset === di ? '收起' : `字段 ${ds.fields.length}` }}
                </button>
                <button class="btn btn-quiet btn-sm" type="button"
                  @click="removeDataset(di)">删除</button>
              </div>

              <div v-if="expandedDataset === di" class="ds-body">
                <label class="field">
                  <span class="label">主键（逗号分隔）</span>
                  <input class="input mono" :value="ds.primaryKey.join(', ')"
                    placeholder="order_id"
                    @input="setList(ds, 'primaryKey', ($event.target as HTMLInputElement).value)" />
                </label>
                <label class="field">
                  <span class="label">说明</span>
                  <input v-model="ds.description" class="input" @input="touchForm" />
                </label>

                <div class="form-grid">
                  <div class="form-grid-row form-grid-head field-head">
                    <span>字段名</span>
                    <span>表达式</span>
                    <span>类型</span>
                    <span>时间</span>
                    <span>概念</span>
                    <span>说明</span>
                  </div>
                  <div v-for="(f, fi) in ds.fields" :key="fi" class="form-grid-row field-row">
                    <input v-model="f.name" class="input mono" placeholder="amount" @input="touchForm" />
                    <input v-model="f.sql" class="input mono" placeholder="amount" @input="touchForm" />
                    <input v-model="f.datatype" class="input mono" placeholder="Decimal" @input="touchForm" />
                    <input v-model="f.isTime" type="checkbox" class="checkbox"
                      aria-label="时间字段" @change="touchForm" />
                    <!-- 概念归属只读：改它走下面的「概念归属」表单（ADR-0015） -->
                    <span class="field-concept mono" :class="{ dim: !f.concept }">
                      {{ f.concept || '—' }}
                    </span>
                    <input v-model="f.description" class="input" placeholder="说明" @input="touchForm" />
                  </div>
                </div>
                <div class="form-actions">
                  <button class="btn btn-quiet btn-sm" type="button" @click="addField(di)">
                    ＋ 字段
                  </button>
                  <button class="btn btn-quiet btn-sm" type="button" @click="removeField(di)">
                    － 最后一个字段
                  </button>
                </div>
              </div>
            </div>
            <button class="btn btn-quiet btn-sm" type="button" @click="addDataset">
              ＋ 新增数据集
            </button>

            <!-- 关系 -->
            <h4 class="form-section">关系</h4>
            <p class="field-note">
              <strong>必须声明基数</strong> —— 不然依赖它的查询会被拒绝（那是 Cairn 在防止
              fan trap，见 ADR-0003）。
            </p>
            <!--
              关系用**两行卡片**，不用六列表格。
              六个输入框挤一行在 1024 宽的编辑器里放不下 —— 实测最后一列被
              截断/溢出。而这些字段本来就分两层语义：
                第一行：这条关系叫什么、会不会放大行数（最要紧的两个）
                第二行：它连的是哪两张表的哪些列
            -->
            <div class="rel-cards">
              <div v-for="(r, ri) in structure.relationships" :key="ri" class="rel-card">
                <div class="rel-line">
                  <label class="rel-field rel-name">
                    <span class="rel-label">关系名</span>
                    <input v-model="r.name" class="input mono" placeholder="orders_to_customer"
                      @input="touchForm" />
                  </label>
                  <label class="rel-field rel-cardinality">
                    <span class="rel-label">基数（会不会放大行数）</span>
                    <select v-model="r.cardinality" class="input" @change="touchForm">
                      <option value="">未声明 —— 依赖它的查询会被拒绝</option>
                      <option value="MANY_TO_ONE">多对一（不放大）</option>
                      <option value="ONE_TO_MANY">一对多（放大）</option>
                      <option value="ONE_TO_ONE">一对一（不放大）</option>
                    </select>
                  </label>
                  <button class="btn btn-quiet btn-sm rel-remove" type="button"
                    @click="removeRelationship(ri)">删除</button>
                </div>
                <div class="rel-line rel-line-join">
                  <label class="rel-field">
                    <span class="rel-label">从（多侧）</span>
                    <input v-model="r.from" class="input mono" placeholder="orders"
                      @input="touchForm" />
                  </label>
                  <span class="rel-arrow" aria-hidden="true">→</span>
                  <label class="rel-field">
                    <span class="rel-label">到（一侧）</span>
                    <input v-model="r.to" class="input mono" placeholder="customer"
                      @input="touchForm" />
                  </label>
                  <label class="rel-field rel-columns">
                    <span class="rel-label">连接列（逗号分隔）</span>
                    <input class="input mono"
                      :value="r.fromColumns.join(', ')"
                      placeholder="customer_id"
                      @input="setList(r, 'fromColumns', ($event.target as HTMLInputElement).value)" />
                  </label>
                  <label class="rel-field rel-hierarchy">
                    <span class="rel-label">层级（可选）</span>
                    <input v-model="r.hierarchy" class="input mono"
                      placeholder="如 Dept，留空表示普通关系"
                      @input="touchForm" />
                  </label>
                  <label v-if="r.hierarchy" class="rel-field rel-closure">
                    <span class="rel-label">闭包表（可选）</span>
                    <input v-model="r.closureTable" class="input mono"
                      placeholder="如 dw.dept_closure"
                      @input="touchForm" />
                  </label>
                </div>
                <p v-if="r.hierarchy" class="rel-hint">
                  这是一条<strong>父子边</strong>：{{ r.from || '子表' }} 的
                  <code class="code-inline">{{ r.fromColumns.join(', ') || '父列' }}</code>
                  指向它自己的 <code class="code-inline">{{ r.toColumns.join(', ') || '标识列' }}</code>，
                  所以必须<strong>自关联</strong>（两边同一张表）。
                  填了之后用户才能按「这棵树往下 / 往上」筛选 —— 默认展开成一段递归查询。
                </p>
                <p v-if="r.hierarchy" class="rel-hint">
                  <strong>闭包表</strong>填了就改走它（一次普通子查询，不再递归）——
                  不支持递归查询的库（如 Doris）上没有它，层级筛选只能被拒绝。
                  表里每行 <code class="code-inline">(ancestor, descendant)</code> 表示「前者是后者
                  的祖先或自己」，所以<strong>每个节点都要有自反行</strong>，
                  并且要存任意深度的祖孙关系。发布前 Cairn 会拿真库探一次，
                  缺行会拦下发布。
                </p>
              </div>
            </div>
            <button class="btn btn-quiet btn-sm" type="button" @click="addRelationship">
              ＋ 新增关系
            </button>

            <!-- 顶层指标只读 -->
            <template v-if="structure.metrics.length > 0">
              <h4 class="form-section">指标（只读）</h4>
              <p class="field-note">
                这一版表单不改指标表达式。它们在 YAML 里，表单保存时会原样保留。
              </p>
              <ul class="metric-list">
                <li v-for="m in structure.metrics" :key="m.name">
                  <code class="mono">{{ m.name }}</code>
                  <span class="dim">{{ m.sql }}</span>
                </li>
              </ul>
            </template>

            <div class="form-actions">
              <button class="btn btn-primary btn-sm" type="button"
                :disabled="!formDirty || !canEdit" @click="applyForm">
                写回编辑器
              </button>
            </div>
            <p class="field-note">
              写回只是把表单内容变成 YAML 填进编辑器，<strong>还要点保存</strong>才写入版本。
            </p>
          </template>
        </section>

        <!-- 编辑器 -->
        <textarea
          v-if="mode === 'yaml' || current.status !== 'DRAFT'"
          v-model="doc"
          class="editor mono"
          spellcheck="false"
          :readonly="current.status !== 'DRAFT' || !canEdit"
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
                  :disabled="current.status !== 'DRAFT' || !canEdit || conceptSaving === row.dataset + '.' + row.field"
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
          <!--
            禁用原因要说出来。之前只有 placeholder（灰色示例文字），
            用户以为已经填好了，然后困惑「编译按钮为什么点不了」。
          -->
          <p v-if="!previewMetrics.trim()" class="field-note preview-hint">
            填一个指标名才能编译。不知道填什么？
            <button class="link-btn" type="button" @click="fillPreviewSample">
              用示例填一下
            </button>
          </p>

          <div class="preview-form">
            <label class="field">
              <span class="label">指标（逗号分隔）</span>
              <input v-model="previewMetrics" class="input mono"
                placeholder="例如 revenue" />
            </label>
            <label class="field">
              <span class="label">分组（逗号分隔）</span>
              <input v-model="previewGroupBy" class="input mono"
                placeholder="例如 customers.region" />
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
            <pre v-if="previewResult.sql" class="code-block code-block-dark">{{ previewResult.sql }}</pre>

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

      <!-- 没有版本时不能只提示一句 —— 用户会停在这里不知道怎么开始。
           和本体页一样，直接给一个能点的入口。 -->
      <div v-else class="note note-warn">
        <strong>这个模型还没有任何版本。</strong>
        写在版本里的内容才算数 —— 建一个草稿，把数据集与指标写进去，再发布。
        <button v-if="canEdit" class="btn btn-primary btn-sm" type="button" @click="newDraft">
          创建第一个草稿
        </button>
      </div>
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
        <div v-if="publishMissingTables.length > 0" class="missing-tables">
          <p class="missing-head">这些表在业务库里找不到：</p>
          <ul>
            <li v-for="(m, i) in publishMissingTables" :key="i">
              <code class="mono">{{ m.source }}</code>
              <span class="dim">（数据集 {{ m.dataset }}）</span>
            </li>
          </ul>
          <p class="field-note">
            检查 source 是否拼错、库/schema 名是否正确，或者迁移还没在业务库执行。
          </p>
        </div>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="showPublish = false">取消</button>
          <button
            v-if="canEdit"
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

/* ── 表单 / YAML 双模式（ADR-0021）──
 * 与本体页保持同一套原语：分段控件、卡片式数据集、
 * 表格行在窄屏塌成单列。
 */
.mode-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px;
  margin: var(--space-3) 0;
  padding: 4px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  box-shadow: var(--shadow-xs);
  width: fit-content;
}

.mode-btn {
  border: 0;
  background: transparent;
  color: var(--ink-soft);
  font: inherit;
  font-size: var(--text-sm);
  font-weight: 500;
  padding: 6px 14px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition:
    color var(--duration-fast) var(--ease-out),
    background-color var(--duration-fast) var(--ease-out),
    box-shadow var(--duration-fast) var(--ease-out);
}

.mode-btn:hover:not(:disabled) { color: var(--ink); }
.mode-btn:disabled { opacity: 0.45; cursor: not-allowed; }

.mode-active {
  background: var(--accent-soft);
  color: var(--accent-ink);
  font-weight: 600;
  box-shadow: inset 0 0 0 1px var(--accent-line);
}

.mode-hint {
  flex-basis: 100%;
  color: var(--ink-soft);
  font-size: var(--text-sm);
  padding: 0 var(--space-2) var(--space-1);
}

.mode-dirty { color: var(--warn-ink); }

.model-meta {
  display: grid;
  grid-template-columns: 1fr 2fr;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}

.form-section {
  margin: var(--space-4) 0 var(--space-2);
  font-size: var(--text-base);
  font-weight: 600;
}

.ds-card {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  margin-bottom: var(--space-3);
  overflow: hidden;
  background: var(--surface);
}

.ds-head {
  display: grid;
  grid-template-columns: 1fr 1.6fr auto auto;
  gap: var(--space-2);
  align-items: center;
  padding: var(--space-3);
  background: var(--surface-sunk);
  border-bottom: 1px solid var(--line);
}

.ds-body { padding: var(--space-3); }

/*
 * 表单里的表格（字段 / 关系）。
 *
 * **必须用独立命名空间。** `.concept-row` / `.concept-table` 是下方
 * 「概念归属」那块的样式（三列：字段 / 下拉 / 状态），定义在本文件更靠后的
 * 位置。新表格若复用同名类，会被那套三列规则覆盖 —— 实测排成三列两行、
 * 第三列被截断。所以这里叫 form-grid / form-grid-row，与它彻底分开。
 */
.form-grid {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  margin-top: var(--space-2);
  /* 列宽有下限，窄屏时横向滚动而不是把输入框压到看不见 */
  overflow-x: auto;
}

.form-grid-row {
  display: grid;
  gap: var(--space-2);
  align-items: center;
  padding: var(--space-2);
  border-top: 1px solid var(--line);
  /*
   * 关键：行宽不能小于内容最小宽度。
   * 否则 grid 会把每列压到 0，输入框缩成一条线 —— 截图里第三列被截断
   * 就是这种压扁的结果。
   */
  min-width: fit-content;
}

/* grid 子项默认 min-width:auto，输入框会被自身最小宽度撑破列宽 */
.form-grid-row > * { min-width: 0; }

.form-grid-row:first-child { border-top: 0; }

/*
 * 字段表六列：名 / 表达式 / 类型 / 时间 / 概念 / 说明
 *
 * 用 minmax(下限, 比例) 而不是纯 fr：纯 fr 在空间不足时会一起缩到 0。
 * 下限保证每列至少能放下 4~5 个字符的输入框。
 */
.field-head, .field-row {
  grid-template-columns:
    minmax(110px, 1.2fr)   /* 字段名 */
    minmax(110px, 1.2fr)   /* 表达式 */
    minmax(80px, 0.8fr)    /* 类型 */
    48px                   /* 时间（复选框，固定） */
    minmax(70px, 0.7fr)    /* 概念（只读文本） */
    minmax(120px, 1.4fr);  /* 说明 */
}

/*
 * 关系用卡片，不用六列表格。
 *
 * 六列在 1024 宽的编辑器里放不下 —— 实测最后一列被截断/溢出。
 * 而这些字段本来分两层语义，拆两行反而更清楚：
 *   上行：关系名 + 基数（会不会放大）+ 删除
 *   下行：从 → 到 + 连接列
 */
.rel-cards {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin-top: var(--space-2);
}

.rel-card {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  padding: var(--space-2) var(--space-3);
  background: var(--surface);
}

.rel-line {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  align-items: flex-end;
}

.rel-line + .rel-line {
  margin-top: var(--space-2);
  padding-top: var(--space-2);
  border-top: 1px dashed var(--line);
}

.rel-field {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1 1 140px;
  min-width: 0;
}

.rel-label {
  font-size: 0.65rem;
  letter-spacing: 0.05em;
  color: var(--ink-faint);
  text-transform: uppercase;
}

/* 关系名通常最长，给宽一点 */
.rel-name { flex: 2 1 200px; }

/* 基数下拉固定宽度：「多对一（不放大）」要放得下 */
.rel-cardinality { flex: 0 0 240px; }

.rel-remove { flex: 0 0 auto; margin-bottom: 1px; }

.rel-arrow {
  color: var(--ink-faint);
  padding-bottom: 0.6em;
  flex: 0 0 auto;
}

.rel-columns { flex: 2 1 200px; }

/* 层级名很短（「Dept」），但要能输入到复合名 */
.rel-hierarchy { flex: 1 1 160px; }
.rel-closure { flex: 1 1 180px; }

.rel-hint {
  margin: 0.25rem 0 0;
  color: var(--ink-soft);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.form-grid-head {
  background: var(--surface-sunk);
  color: var(--ink-soft);
  font-size: var(--text-sm);
  position: sticky;
  top: 0;
}

.field-concept { font-size: var(--text-sm); }

.checkbox { justify-self: start; }

.form-actions {
  display: flex;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

.metric-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.metric-list li { display: flex; gap: var(--space-2); align-items: baseline; }

.missing-tables {
  margin-top: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--danger);
  border-radius: var(--radius);
  background: var(--danger-soft);
}

.missing-head { margin: 0 0 var(--space-1); font-weight: 600; }

.missing-tables ul {
  margin: 0;
  padding-left: 1.2em;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

@media (max-width: 900px) {
  .model-meta { grid-template-columns: 1fr; }
  .ds-head { grid-template-columns: 1fr; }
  /*
   * 字段表**不塌成单列**：六个输入框竖着堆会让用户对不上哪行是哪行。
   * 保留表格形态 + 横向滚动（.form-grid 已设 overflow-x），表头也保留。
   */
  /* 关系卡片本来就是 flex，窄屏让它整体竖排更好读 */
  .rel-line { flex-direction: column; align-items: stretch; }
  .rel-cardinality { flex: 1 1 auto; }
  .rel-arrow { display: none; }
  .rel-remove { align-self: flex-end; }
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
  height: 34px;
  padding: 0 30px 0 10px;
  border-radius: var(--radius-sm);
  background-position: right 8px center;
  background-size: 13px 13px;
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
.preview-hint {
  margin: 0 0 var(--space-2);
}

.link-btn {
  border: 0;
  background: none;
  padding: 0;
  color: var(--danger-ink);
  font: inherit;
  text-decoration: underline;
  cursor: pointer;
}

.preview-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: var(--space-3);
  align-items: end;
}

.preview-result { margin-top: var(--space-4); }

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
  border: 1px solid var(--line);
  border-radius: var(--radius);
}

/* 有回归：用危险色。这是发布者最该停下来看一眼的地方。 */
.impact-bad {
  border-color: var(--danger-line);
  border-left: 3px solid var(--danger);
  background: var(--danger-soft);
  color: var(--danger-ink);
}

/* 修复：用绿色。它证明这次改动是正向的 —— 只报坏消息会让人以为
   每次发布都是坏事。 */
.impact-good {
  border-color: var(--ok-line);
  border-left: 3px solid var(--ok);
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
  border: 1px solid var(--warn-line);
  border-left: 3px solid var(--warn);
  color: var(--warn-ink);
  border-radius: var(--radius);
  font-size: var(--text-sm);
  line-height: 1.7;
}

.publish-warning p + p { margin-top: var(--space-2); }
</style>
